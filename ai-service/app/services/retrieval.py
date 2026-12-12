"""混合检索。

链路位置：Agent 在回答前调用 ``search`` 召回资料；``knowledge_search`` 工具也走这里。
流程：两路召回 -> 相关性闸门 -> RRF 融合 -> 重排序（Rerank）-> 截到 top_k。
候选召回由可替换的后端完成：
- ``MilvusIndexStore``（默认）：Milvus 里的稠密向量 + 内置 BM25 两路召回，多实例共享；
- ``IndexStore``（本地 JSON，离线 / 单测）：整库读入内存后暴力计算。
两种后端都返回"向量一路、BM25 一路"各自排好序的候选，融合（RRF）统一在这里做，排序口径一致。
"""
from __future__ import annotations

import asyncio
import logging
import math
import time
from collections import Counter
from collections.abc import Sequence
from dataclasses import dataclass
from typing import Protocol

import numpy as np

from app.core.config import Settings
from app.core.metrics import RERANK_SECONDS, RETRIEVAL_EMPTY, RETRIEVAL_SECONDS
from app.services.embedder import LOCAL_SPACE, EmbeddingService
from app.services.index_store import ChunkRecord, IndexStore
from app.services.reranker import RerankCandidate, Reranker, build_reranker, rerank_order
from app.utils.lexicon import expansions
from app.utils.text import covers_terms, query_terms, strip_follow_up, tokenize

logger = logging.getLogger(__name__)


@dataclass(frozen=True)
class RetrievedChunk:
    """一条检索结果，也是 citations 事件与 prompt 资料的数据来源。

    Attributes:
        chunk_id: 切块 ID ``{doc_id}-{index}``，Agent 合并多次检索结果时据此去重。
        doc_id: 文档 ID，对应 ``kb_document.id``；输出到 citations 的 ``documentId``。
        title: 文档标题；输出到 citations 的 ``title``。
        text: 切块原文。
        score: 相关度分，保留 4 位小数；输出到 citations 的 ``score``。
            开启重排时是重排器的分数（本地重排约在 0~2，远程模型一般在 0~1），否则是 RRF 融合分
            （约在 (0, 2/61]）。只用于排序与相对比较，不代表概率。
    """

    chunk_id: str
    doc_id: str
    title: str
    text: str
    score: float


#: 每一路参与融合的候选数。RRF 只看名次，两路各取前 50 已足够覆盖 top_k 的候选。
RRF_DEPTH = 50
#: RRF 平滑常数，原论文经验值，用于压平头部名次之间的差距。
RRF_K = 60


@dataclass(frozen=True)
class Candidate:
    """某一路召回的一个候选切块（不带分数，名次即它在列表中的位置）。"""

    chunk_id: str
    doc_id: str
    title: str
    text: str


class CandidateSource(Protocol):
    """候选召回后端。两路列表都应已按相关度降序、只包含命中的切块、最多 ``depth`` 条。"""

    async def candidates(self, kb_ids: Sequence[str], query: str, query_vector: np.ndarray, query_space: str,
                         exclude: frozenset[str] | set[str] | None,
                         depth: int) -> tuple[list[Candidate], list[Candidate]]:
        """在这些知识库里召回，返回 (向量一路, BM25 一路)。"""
        ...


class LocalCandidateSource:
    """本地 JSON 索引的召回：整库读入内存，余弦与 BM25 都在 Python 里暴力计算，复杂度 O(块数)。"""

    def __init__(self, store: IndexStore):
        self._store = store

    async def candidates(self, kb_ids: Sequence[str], query: str, query_vector: np.ndarray, query_space: str,
                         exclude: frozenset[str] | set[str] | None,
                         depth: int) -> tuple[list[Candidate], list[Candidate]]:
        # 首次加载要读文件、解码向量，放线程池避免阻塞事件循环；多个库合在一起打分，BM25 统计口径与 Milvus 一致
        chunks = [chunk for kb_id in kb_ids for chunk in await asyncio.to_thread(self._store.load_chunks, kb_id)]
        if exclude:
            # 在打分之前过滤：被排除的文档不占名额，也不影响 BM25 的统计
            chunks = [c for c in chunks if c.doc_id not in exclude]
        if not chunks:
            return [], []
        vector_scores = _cosine_scores(chunks, query_vector, query_space)
        bm25_scores = _bm25_scores(chunks, tokenize(query))
        return _top(chunks, vector_scores, depth), _top(chunks, bm25_scores, depth)


def _top(chunks: list[ChunkRecord], scores: list[float], depth: int) -> list[Candidate]:
    """按分数降序取前 depth 个得分为正的切块；得分为 0 表示这一路完全未命中。"""
    order = sorted(range(len(chunks)), key=lambda i: scores[i], reverse=True)[:depth]
    return [Candidate(chunks[i].chunk_id, chunks[i].doc_id, chunks[i].title, chunks[i].text)
            for i in order if scores[i] > 0]


class RetrievalService:
    """混合检索：BM25 + 向量余弦，使用 RRF 融合。

    为什么不用单一向量检索：
    - 本地哈希向量更像"词面相似"，纯向量会丢掉精确关键词；
    - 用户问题经常包含专有名词、编号、金额，BM25 在这些场景更稳；
    - RRF 不需要两路分数量纲对齐，工程上比加权求和更稳。

    协作对象：候选召回后端（``MilvusIndexStore`` 或本地 ``IndexStore``）、``EmbeddingService``（问题向量化）、
    ``Reranker``（重排，可关闭）。
    """

    def __init__(self, source: CandidateSource | IndexStore, embedder: EmbeddingService, settings: Settings,
                 reranker: Reranker | None = None):
        # 传入本地 IndexStore 时自动包一层本地召回，单测与离线模式不需要 Milvus
        self._source: CandidateSource = LocalCandidateSource(source) if isinstance(source, IndexStore) else source
        self._embedder = embedder
        self._settings = settings
        # 未显式传入时按配置构建：RERANK_ENABLED=false 时为 None，退回纯融合排序
        self._reranker = reranker if reranker is not None else build_reranker(settings)

    async def search(self, kb_ids: str | Sequence[str], query: str, top_k: int | None = None,
                     exclude: frozenset[str] | set[str] | None = None) -> list[RetrievedChunk]:
        """在指定知识库中检索。

        Args:
            kb_ids: 一个知识库 ID，或多个（没有绑定知识库的会话检索用户可读的全部知识库，合在一起排序）；
                为空返回空列表。
            query: 查询文本；为空白返回空列表。
            top_k: 返回条数上限，None 或 0 时使用 ``settings.retrieval_top_k``。
            exclude: 不允许出现在结果里的文档 ID（读者看不到的密级文档、已过期或被取代的版本）。
                在召回阶段过滤（Milvus 里是标量过滤条件），被排除的文档不会占用 top_k 名额。

        Returns:
            按相关度降序的结果（开启重排时按重排分，否则按融合分），两路都没有命中的块不会出现。

        Raises:
            ValueError: 知识库 ID 含非法字符。
            Exception: Milvus 不可用时原样抛出，由调用方（Agent / 工具）降级处理。
        """
        scope = [kb_ids] if isinstance(kb_ids, str) else list(kb_ids)
        scope = list(dict.fromkeys(kb_id for kb_id in scope if kb_id))
        if not scope or not query.strip():
            return []
        started = time.perf_counter()
        try:
            results = await self._search(scope, query, top_k, exclude)
        finally:
            RETRIEVAL_SECONDS.observe(time.perf_counter() - started)
        if not results:
            RETRIEVAL_EMPTY.inc()
        return results

    async def _search(self, kb_ids: list[str], query: str, top_k: int | None,
                      exclude: frozenset[str] | set[str] | None) -> list[RetrievedChunk]:
        query = strip_follow_up(query)
        limit = top_k or self._settings.retrieval_top_k
        query_vector, query_space = await self._embedder.embed_query(query)
        terms = query_terms(query)
        # 关键词一路带上主题词的同义写法（"营收" -> "营业收入"、"去年" -> "2025"）：Milvus 的 BM25 用它自己的分词，
        # 只有把这些写法放进查询文本，原文用词和问法不一致的切块才召回得到；向量一路仍用原问题
        extra = expansions(terms)
        keyword_query = query + (" " + " ".join(extra) if extra else "")
        dense, sparse = await self._source.candidates(kb_ids, keyword_query, query_vector, query_space, exclude,
                                                      RRF_DEPTH)
        # 相关性闸门：BM25 会被"公司""多少"这类高频词抬分，本地哈希向量也只是字面相似，
        # 知识库里根本没有答案的问题照样能召回几篇"看起来相关"的文档——回答会引用无关内容，
        # 知识缺口也永远不会被上报。所以字面类的召回要求切块真的包含问题的主题词。
        # 真实语义模型的向量召回不受此限制（同义改写不含原词也应该命中）。
        sparse = [c for c in sparse if _covers(c, terms)]
        if query_space == LOCAL_SPACE:
            dense = [c for c in dense if _covers(c, terms)]
        if self._reranker is None:
            return fuse(dense, sparse, limit)
        # 重排只在融合结果的前 N 个里调整顺序：召回漏掉的它救不回来，但能把"真正回答了问题"的块提到前面
        fused = fuse(dense, sparse, max(limit, self._settings.rerank_candidates))
        return await self._rerank(query, fused, limit)

    async def _rerank(self, query: str, fused: list[RetrievedChunk], limit: int) -> list[RetrievedChunk]:
        """按重排分重新排序并截到 limit；重排器异常时保持融合顺序，不影响回答。"""
        if len(fused) <= 1:
            return fused[:limit]
        started = time.perf_counter()
        try:
            scores = await self._reranker.scores(
                query, [RerankCandidate(c.chunk_id, c.title, c.text) for c in fused])
            RERANK_SECONDS.labels(self._reranker.name).observe(time.perf_counter() - started)
        except Exception as exc:  # noqa: BLE001
            logger.warning("rerank failed, keep fusion order: %s", exc)
            return fused[:limit]
        return [RetrievedChunk(chunk_id=fused[i].chunk_id, doc_id=fused[i].doc_id, title=fused[i].title,
                               text=fused[i].text, score=round(scores[i], 4))
                for i in rerank_order(scores)[:limit]]


def _covers(candidate: Candidate, terms: list[str]) -> bool:
    return covers_terms(candidate.title + " " + candidate.text, terms)


def fuse(dense: list[Candidate], sparse: list[Candidate], limit: int, k: int = RRF_K) -> list[RetrievedChunk]:
    """Reciprocal Rank Fusion：fused(d) = Σ_路 1 / (k + rank_路(d))。

    只看名次不看原始分值，因此 BM25 的无界分数与余弦的 [0, 1] 分数无需归一化即可融合；
    两路都命中的切块分数更高。只出现在列表里的切块才有贡献，两路都没命中的不会出现。
    """
    fused: dict[str, float] = {}
    seen: dict[str, Candidate] = {}
    for ranked in (dense, sparse):
        for rank, candidate in enumerate(ranked, start=1):
            fused[candidate.chunk_id] = fused.get(candidate.chunk_id, 0.0) + 1.0 / (k + rank)
            seen.setdefault(candidate.chunk_id, candidate)
    order = sorted(fused, key=lambda chunk_id: fused[chunk_id], reverse=True)[:limit]
    return [RetrievedChunk(chunk_id=c, doc_id=seen[c].doc_id, title=seen[c].title, text=seen[c].text,
                           score=round(fused[c], 4)) for c in order]


def _cosine_scores(chunks: list[ChunkRecord], query_vector: np.ndarray, query_space: str) -> list[float]:
    """计算每个块与查询的余弦相似度，负值截为 0。

    只有与查询向量处于同一向量空间（同一模型、同一维度）的块才计算；其余块向量分记 0，
    只靠 BM25 一路参与排序。不同空间的向量即使维度相同，点积也没有意义。
    出现这种情况通常是换过向量模型，或远程向量化临时失败退回了本地哈希，重建索引后即可恢复。
    """
    scores = [0.0] * len(chunks)
    if query_vector.size == 0:
        return scores
    comparable = [i for i, chunk in enumerate(chunks)
                  if chunk.space == query_space and chunk.vector.size == query_vector.size]
    if len(comparable) < len(chunks):
        logger.warning("vector space mismatch: query=%s, %s of %s chunks skipped for vector scoring",
                       query_space, len(chunks) - len(comparable), len(chunks))
    if not comparable:
        return scores
    matrix = np.vstack([chunks[i].vector for i in comparable])
    # 两侧都已 L2 归一化，点积即余弦
    similarities = matrix @ query_vector
    for position, index in enumerate(comparable):
        # 负相关在 RRF 中没有意义，归零后不参与排名贡献
        scores[index] = max(0.0, float(similarities[position]))
    return scores


def _bm25_scores(chunks: list[ChunkRecord], query_tokens: list[str],
                 k1: float = 1.5, b: float = 0.75) -> list[float]:
    """Okapi BM25。

    score(D, Q) = Σ_q IDF(q) · f(q, D) · (k1 + 1) / (f(q, D) + k1 · (1 - b + b · |D| / avgdl))

    Args:
        chunks: 全部切块，每个块即一篇"文档"。
        query_tokens: 查询分词结果；重复词会被重复计分。
        k1: 词频饱和参数，越大词频增益越接近线性。
        b: 长度归一化强度，0 不考虑块长，1 完全按块长归一。
    """
    if not query_tokens:
        return [0.0] * len(chunks)
    token_counts = [Counter(chunk.tokens) for chunk in chunks]
    # |D|：块的词数
    lengths = [sum(counts.values()) for counts in token_counts]
    # avgdl：知识库内平均块长
    avg_length = sum(lengths) / max(1, len(lengths))
    # df(q)：包含查询词 q 的块数，只统计查询中出现的词
    document_frequency: Counter[str] = Counter()
    for counts in token_counts:
        for token in set(counts):
            if token in query_tokens:
                document_frequency[token] += 1

    total = len(chunks)
    scores = []
    for counts, length in zip(token_counts, lengths):
        score = 0.0
        for token in query_tokens:
            # f(q, D)：查询词在该块中的出现次数
            frequency = counts.get(token, 0)
            if frequency == 0:
                continue
            df = document_frequency.get(token, 0)
            # IDF 用 Lucene 的 +1 变体：log(1 + (N - df + 0.5) / (df + 0.5))，保证恒为正，
            # 原始公式在 df > N/2 时为负，会让常见词反而拉低分数
            idf = math.log(1 + (total - df + 0.5) / (df + 0.5))
            # 分母中的长度项：块长于平均值时惩罚，短于平均值时奖励
            denominator = frequency + k1 * (1 - b + b * length / max(avg_length, 1e-6))
            score += idf * frequency * (k1 + 1) / denominator
        scores.append(score)
    return scores
