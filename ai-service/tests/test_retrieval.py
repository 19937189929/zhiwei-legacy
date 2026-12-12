import numpy as np
import pytest

from app.core.config import Settings
from app.services.chunker import split_text
from app.services.embedder import EmbeddingService
from app.services.index_store import IndexStore
from app.services.retrieval import RetrievalService
from app.utils.text import tokenize


@pytest.fixture()
def settings(tmp_path):
    """离线配置，数据目录指向临时目录，不读 .env。"""
    return Settings(
        _env_file=None,
        data_dir=tmp_path,
        offline_stream_delay=0,
    )


@pytest.mark.asyncio
async def test_hybrid_search_prefers_relevant_document(settings, tmp_path):
    """混合检索把与问题相关的差旅制度排在休假制度之前，且融合分大于 0。"""
    store = IndexStore(tmp_path / "index")
    embedder = EmbeddingService(settings)
    retrieval = RetrievalService(store, embedder, settings)

    policy = (
        "差旅报销需要提交出差申请单、交通票据、住宿发票。"
        "一线城市住宿标准为每晚六百元，二线城市为四百元。"
        "超出标准需要部门负责人审批。"
    )
    handbook = (
        "公司年假按入职年限计算，满一年五天，满三年十天。"
        "请假需要在系统中提前申请，并同步直属主管。"
    )

    for doc_id, title, text in (("10", "差旅制度", policy), ("11", "休假制度", handbook)):
        pieces = split_text(text, 200, 40)
        vectors = await embedder.embed(pieces)
        store.add_document("1", doc_id, title,
                           [(piece, tokenize(piece), vector) for piece, vector in zip(pieces, vectors)])

    results = await retrieval.search("1", "出差住宿标准是多少", top_k=5)

    assert results
    assert results[0].doc_id == "10"
    assert "住宿" in results[0].text
    assert results[0].score > 0


@pytest.mark.asyncio
async def test_search_across_several_knowledge_bases(settings, tmp_path):
    """没有绑定知识库的会话传入可读的全部知识库：范围内的库合在一起排序，范围外的库不出现，排除列表照样生效。"""
    store = IndexStore(tmp_path / "index")
    embedder = EmbeddingService(settings)
    retrieval = RetrievalService(store, embedder, settings)
    docs = (("1", "10", "差旅制度", "一线城市住宿标准为每晚六百元，超出标准需要部门负责人审批。"),
            ("2", "20", "外派补贴", "外派员工住宿标准为每晚八百元，由项目经费列支。"),
            ("3", "30", "别人的差旅制度", "住宿标准为每晚一千元。"))
    for kb_id, doc_id, title, text in docs:
        vector = (await embedder.embed([text]))[0]
        store.add_document(kb_id, doc_id, title, [(text, tokenize(text), vector)])

    results = await retrieval.search(["1", "2"], "住宿标准是多少", top_k=5)
    assert {r.doc_id for r in results} == {"10", "20"}

    hidden = await retrieval.search(["1", "2"], "住宿标准是多少", top_k=5, exclude={"20"})
    assert [r.doc_id for r in hidden] == ["10"]
    # 空范围（一个可读的库都没有）不检索
    assert await retrieval.search([], "住宿标准是多少") == []


@pytest.mark.asyncio
async def test_search_returns_empty_for_unknown_kb(settings, tmp_path):
    """不存在的知识库返回空列表而不是抛异常。"""
    retrieval = RetrievalService(IndexStore(tmp_path / "index"), EmbeddingService(settings), settings)
    assert await retrieval.search("missing", "报销", top_k=3) == []


@pytest.mark.asyncio
async def test_local_embedding_is_normalized(settings):
    """本地哈希向量为单位向量，且同一文本两次向量化结果一致（可复现）。"""
    embedder = EmbeddingService(settings)
    vectors = await embedder.embed(["差旅报销", "差旅报销"])
    assert vectors.shape[0] == 2
    assert np.allclose(np.linalg.norm(vectors, axis=1), 1.0, atol=1e-4)
    assert np.allclose(vectors[0], vectors[1])


@pytest.mark.asyncio
async def test_excluded_documents_never_appear_and_do_not_take_slots(settings, tmp_path):
    """读者看不到的密级文档：即使最相关也不出现在结果里，并且不占用 top_k 名额。"""
    store = IndexStore(tmp_path / "index")
    embedder = EmbeddingService(settings)
    retrieval = RetrievalService(store, embedder, settings)
    confidential = "高管薪酬方案：总监年薪八十万，副总裁年薪一百五十万，期权另计。"
    public = "员工薪酬按月发放，每月十日发薪，年终奖根据绩效评定。"
    for doc_id, title, text in (("20", "高管薪酬（机密）", confidential), ("21", "薪酬发放制度", public)):
        pieces = split_text(text, 200, 40)
        vectors = await embedder.embed(pieces)
        store.add_document("2", doc_id, title,
                           [(piece, tokenize(piece), vector) for piece, vector in zip(pieces, vectors)])

    unrestricted = await retrieval.search("2", "薪酬", top_k=2)
    restricted = await retrieval.search("2", "薪酬", top_k=1, exclude={"20"})

    assert {r.doc_id for r in unrestricted} == {"20", "21"}
    # top_k=1 时名额给了可见的文档，而不是被排除的机密文档占掉后返回空
    assert [r.doc_id for r in restricted] == ["21"]

