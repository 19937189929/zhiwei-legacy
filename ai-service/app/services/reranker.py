"""重排序（Rerank）：召回之后、生成之前，对融合后的候选切块重新打分排序。

链路位置：``RetrievalService.search`` 先做两路召回 + RRF 融合，取前 ``rerank_candidates`` 个候选交给这里，
重排后再截到 top_k。

为什么召回之后还要重排：
- 召回（向量 / BM25）是"问题和切块分别编码再比较"，速度快但只看词面或整体语义，
  分不清"出差住宿标准"和"出差交通标准"这种局部差异；
- 重排把"问题 + 切块"放在一起逐条打分（cross-encoder 的思路），能看到问题里每个词在切块里的具体位置，
  精度高但慢，所以只对召回出的几十个候选做。

两种实现，按配置自动选择：
- ``RemoteReranker``：调用 ``{RERANK_BASE_URL}/rerank``（Jina / Cohere / SiliconFlow / Xinference 部署的
  bge-reranker 等都兼容这个协议），失败时退回本地重排，不影响回答；
- ``LocalReranker``：离线可用的轻量重排，按"切块里最能回答问题的那一句"打分，见类注释。
"""
from __future__ import annotations

import logging
import math
import re
from dataclasses import dataclass
from typing import Protocol

import httpx

from app.core.config import Settings
from app.core.metrics import RERANK_FALLBACK
from app.utils.lexicon import contains
from app.utils.text import query_terms, split_sentences, strip_follow_up

logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class RerankCandidate:
    """待重排的候选：``RetrievedChunk`` 的最小子集，避免与 retrieval 模块循环依赖。"""

    chunk_id: str
    title: str
    text: str


class Reranker(Protocol):
    """重排器：返回与 ``candidates`` 一一对应的相关度分数，越大越相关。"""

    name: str

    async def scores(self, query: str, candidates: list[RerankCandidate]) -> list[float]:
        ...


# ------------------------------------------------------------------ 本地重排

#: 问"多少 / 几 / 多久 / 比例"这类数量的问题，答案句里一定有数字
_QUANTITY = re.compile(r"多少|几|多久|多长|多大|比例|标准|上限|税率|费用|价格|金额")
_DIGIT = re.compile(r"\d")


class LocalReranker:
    """离线重排：以"切块里与问题最匹配的一句"作为切块得分。

    召回阶段的 BM25 是按整块统计的：一个 700 字的切块只要零散出现几个问题词就能排很前，
    而真正回答问题的段落可能因为篇幅短、用词少排在后面。重排改成在句子粒度上看——
    问题的主题词集中出现在同一句里，且问数量时这句带数字，才说明这块真正回答了问题。

    句子得分 = 命中主题词的覆盖率（按词长加权，长词更有区分度）
              + 问数量时句子含数字的加分
              + 标题命中主题词的加分（文档名就是主题时，正文往往不再重复主题词）。
    切块得分 = 最高句子得分 + 0.1 × 次高句子得分（同一块里有多句相关时略微加分）。

    它不是语义模型：同义改写只认词表里收录的（"营收"对"营业收入"，见 ``lexicon``），其余是 ``RemoteReranker`` 的事；
    但能把"主题词散落全文"的块和"一句话正面回答"的块区分开，离线模式下效果明显（见 tests/retrieval_eval.py）。
    """

    name = "local"

    async def scores(self, query: str, candidates: list[RerankCandidate]) -> list[float]:
        query = strip_follow_up(query)
        terms = query_terms(query)
        if not terms:
            return [0.0] * len(candidates)
        wants_number = bool(_QUANTITY.search(query))
        weights = {term: math.log2(1 + len(term)) for term in terms}
        total = sum(weights.values())
        return [self._score(c, weights, total, wants_number) for c in candidates]

    @staticmethod
    def _score(candidate: RerankCandidate, weights: dict[str, float], total: float, wants_number: bool) -> float:
        # 标题上下文 = 文档名 + 切片里的标题行（章节路径"# 第三章 差旅费 > 第九条 住宿标准"、Markdown 小标题）：
        # 正文里常常不再重复"住宿标准"这类主题词，标题行本身又不算答案句（split_sentences 会跳过）。
        # 试过把每句话和它所在小节的标题合起来算覆盖率：长文档和调优集更好，验收集少中一题，没有采用（见 chunk_eval）
        headings = " ".join(line.lstrip("#").strip() for line in candidate.text.splitlines()
                            if line.startswith("#"))
        title = f"{candidate.title} {headings}".lower()
        title_hit = sum(w for term, w in weights.items() if contains(title, term)) / total
        best = second = 0.0
        for sentence in split_sentences(candidate.text):
            lowered = sentence.lower()
            if len(lowered.strip()) < 4:
                continue
            coverage = sum(w for term, w in weights.items() if contains(lowered, term)) / total
            if coverage == 0:
                continue
            score = coverage
            if wants_number and _DIGIT.search(sentence):
                score += 0.3
            if score > best:
                best, second = score, best
            elif score > second:
                second = score
        return round(best + 0.1 * second + 0.4 * title_hit, 4)


# ------------------------------------------------------------------ 远程重排


class RemoteReranker:
    """调用标准 ``/rerank`` 接口（cross-encoder 模型，如 bge-reranker-v2-m3）。

    请求：``{"model", "query", "documents": [str], "top_n"}``；
    响应：``{"results": [{"index", "relevance_score"}]}``——Jina、Cohere v2、SiliconFlow、Xinference 都是这个格式。
    调用失败（超时、5xx、格式不对）时记告警并退回 ``fallback``，一次失败不影响回答，只是精度回到本地重排。
    """

    name = "remote"

    def __init__(self, settings: Settings, fallback: Reranker, client: httpx.AsyncClient | None = None):
        self._settings = settings
        self._fallback = fallback
        self._client = client

    async def scores(self, query: str, candidates: list[RerankCandidate]) -> list[float]:
        if not candidates:
            return []
        try:
            return await self._remote(query, candidates)
        except Exception as exc:  # noqa: BLE001
            logger.warning("remote rerank failed, fallback to local: %s", exc)
            RERANK_FALLBACK.inc()
            return await self._fallback.scores(query, candidates)

    async def _remote(self, query: str, candidates: list[RerankCandidate]) -> list[float]:
        url = self._settings.rerank_base_url.rstrip("/") + "/rerank"
        headers = {"Authorization": f"Bearer {self._settings.rerank_api_key}"} if self._settings.rerank_api_key else {}
        # 标题拼在正文前面：很多切块正文不再重复文档主题，标题是重要的相关性信号
        documents = [f"{c.title}\n{c.text}" for c in candidates]
        payload = {"model": self._settings.rerank_model, "query": query, "documents": documents,
                   "top_n": len(documents)}
        client = self._client or httpx.AsyncClient(timeout=self._settings.rerank_timeout_seconds)
        try:
            response = await client.post(url, json=payload, headers=headers)
            response.raise_for_status()
            results = response.json()["results"]
        finally:
            if self._client is None:
                await client.aclose()
        scores = [0.0] * len(candidates)
        for item in results:
            scores[int(item["index"])] = float(item["relevance_score"])
        return scores


def build_reranker(settings: Settings) -> Reranker | None:
    """按配置选择重排器：关闭时返回 None；配置了 ``RERANK_BASE_URL`` 用远程模型，否则用本地重排。"""
    if not settings.rerank_enabled:
        return None
    local = LocalReranker()
    if settings.rerank_base_url and settings.rerank_model:
        return RemoteReranker(settings, local)
    return local


def rerank_order(scores: list[float]) -> list[int]:
    """按重排分数降序给出下标；同分时保持原（融合）顺序，sorted 是稳定排序。"""
    return sorted(range(len(scores)), key=lambda i: scores[i], reverse=True)
