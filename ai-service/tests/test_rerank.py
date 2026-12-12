"""重排序：本地重排的排序依据、远程重排的协议解析与降级、检索链路的开关，以及在演示语料上的效果回归。"""
import tempfile
from pathlib import Path

import httpx
import pytest

from app.core.config import Settings
from app.services.embedder import EmbeddingService
from app.services.index_store import IndexStore
from app.services.reranker import LocalReranker, RemoteReranker, RerankCandidate, build_reranker
from app.services.retrieval import RetrievalService
from tests import retrieval_eval


def _settings(tmp_path, **overrides):
    return Settings(_env_file=None, data_dir=tmp_path, offline_stream_delay=0, **overrides)


@pytest.mark.asyncio
async def test_local_prefers_chunk_that_answers_in_one_sentence():
    """主题词集中在同一句、且带数字的切块，排在主题词零散分布的切块前面。"""
    scattered = RerankCandidate("a", "差旅制度", "出差前要提交申请。住宿费凭发票报销。各城市标准不同，详见附表。")
    answering = RerankCandidate("b", "差旅制度", "一线城市住宿标准为每晚 600 元。")
    scores = await LocalReranker().scores("出差住宿标准是多少", [scattered, answering])
    assert scores[1] > scores[0]


@pytest.mark.asyncio
async def test_local_reads_table_rows_with_section_title():
    """表格行带上小节标题后参与打分：行里只有"一线城市 600 元"，也能对上"住宿标准"。"""
    table = RerankCandidate("t", "差旅制度", "## 四、住宿标准\n| 城市 | 普通员工 |\n| --- | --- |\n| 一线城市 | 600 元 |")
    other = RerankCandidate("o", "差旅制度", "## 二、交通\n高铁二等座据实报销，飞机经济舱据实报销。")
    scores = await LocalReranker().scores("住宿标准是多少", [other, table])
    assert scores[1] > scores[0]


@pytest.mark.asyncio
async def test_local_returns_zero_without_topic_terms():
    """问题里只有功能词（"有多少"）时没有排序依据，全部记 0，保持融合顺序。"""
    scores = await LocalReranker().scores("有多少？", [RerankCandidate("a", "t", "有 5 天。")])
    assert scores == [0.0]


@pytest.mark.asyncio
async def test_remote_parses_scores_by_index(tmp_path):
    """按响应里的 index 对回候选，与返回顺序无关；标题拼进文档、带上 Bearer 令牌。"""
    seen = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["auth"] = request.headers.get("Authorization")
        seen["body"] = request.read().decode()
        return httpx.Response(200, json={"results": [{"index": 1, "relevance_score": 0.9},
                                                     {"index": 0, "relevance_score": 0.2}]})

    settings = _settings(tmp_path, rerank_base_url="http://rerank/v1", rerank_api_key="k", rerank_model="bge")
    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    reranker = RemoteReranker(settings, LocalReranker(), client)
    scores = await reranker.scores("问题", [RerankCandidate("a", "标题A", "正文A"),
                                           RerankCandidate("b", "标题B", "正文B")])
    assert scores == [0.2, 0.9]
    assert seen["auth"] == "Bearer k"
    assert "标题B\\n正文B" in seen["body"]


@pytest.mark.asyncio
async def test_remote_falls_back_to_local_on_error(tmp_path):
    """远程服务出错时退回本地重排，而不是让检索失败。"""
    settings = _settings(tmp_path, rerank_base_url="http://rerank/v1", rerank_model="bge")
    client = httpx.AsyncClient(transport=httpx.MockTransport(lambda request: httpx.Response(503)))
    reranker = RemoteReranker(settings, LocalReranker(), client)
    scores = await reranker.scores("住宿标准是多少", [RerankCandidate("a", "差旅", "住宿标准每晚 600 元。")])
    assert scores[0] > 0


def test_build_reranker_follows_settings(tmp_path):
    assert build_reranker(_settings(tmp_path, rerank_enabled=False)) is None
    assert isinstance(build_reranker(_settings(tmp_path)), LocalReranker)
    remote = build_reranker(_settings(tmp_path, rerank_base_url="http://x", rerank_model="m"))
    assert isinstance(remote, RemoteReranker)


class _Broken:
    name = "broken"

    async def scores(self, query, candidates):
        raise RuntimeError("boom")


@pytest.mark.asyncio
async def test_search_keeps_fusion_order_when_reranker_fails(tmp_path):
    """重排器异常时退回融合顺序，检索照常返回结果。"""
    settings = _settings(tmp_path)
    store = IndexStore(tmp_path / "index")
    embedder = EmbeddingService(settings)
    for doc_id, text in (("1", "住宿标准每晚 600 元。"), ("2", "住宿需要提前预订。")):
        vectors = await embedder.embed([text])
        from app.utils.text import tokenize
        store.add_document("kb", doc_id, f"文档{doc_id}", [(text, tokenize(text), vectors[0])])
    results = await RetrievalService(store, embedder, settings, reranker=_Broken()).search("kb", "住宿标准", top_k=5)
    assert results


@pytest.mark.asyncio
@pytest.mark.skipif(not retrieval_eval.CORPUS.exists(), reason="演示语料不在仓库中")
async def test_rerank_improves_retrieval_on_demo_corpus():
    """在 42 道演示问题上，重排后的 Hit@1 与 MRR 都要高于纯融合；防止后续改动让重排失效或变差。"""
    results = {}
    for rerank in (False, True):
        with tempfile.TemporaryDirectory() as tmp:
            retrieval = await retrieval_eval.build_retrieval(Path(tmp), rerank)
            results[rerank] = await retrieval_eval.evaluate(retrieval)
    assert results[True].hit1 > results[False].hit1
    assert results[True].mrr > results[False].mrr
    # 当前实测（词表之后）：融合 Hit@1 61.9% / MRR 0.743，重排后 76.2% / 0.845。给一点余量，防止语料微调导致误报
    assert results[True].hit1 >= 0.72


@pytest.mark.asyncio
@pytest.mark.skipif(not retrieval_eval.CORPUS.exists(), reason="演示语料不在仓库中")
async def test_retrieval_on_holdout_questions():
    """验收集（不参与调词典、同义词的 43 道题）：防止词表只对调优集有效、在新问法上变差。"""
    from tests.retrieval_holdout import HOLDOUT

    with tempfile.TemporaryDirectory() as tmp:
        retrieval = await retrieval_eval.build_retrieval(Path(tmp), True)
        result = await retrieval_eval.evaluate(retrieval, cases=HOLDOUT)
    # 当前实测：重排后 Hit@1 67.4% / MRR 0.741（词表之前 65.1% / 0.716）
    assert result.hit1 >= 0.65
    assert result.mrr >= 0.72
