"""检索相关性闸门：知识库里没有答案的问题不能靠高频词召回无关文档。"""
import pytest

from app.core.config import Settings
from app.services.chunker import split_text
from app.services.embedder import EmbeddingService
from app.services.index_store import IndexStore
from app.services.retrieval import RetrievalService
from app.utils.text import covers_terms, query_terms, tokenize


def test_query_terms_drop_question_words_and_rejoin_split_words():
    assert query_terms("年假有多少天？") == ["年假"]            # jieba 切成"年/假"，重新拼回
    assert query_terms("那餐补呢？") == ["餐补"]                # 追问的承接词不算主题
    assert query_terms("公司有健身房吗") == ["健身房"]
    assert "p0" in query_terms("P0 故障和 P1 故障的响应要求有什么不同？")
    assert query_terms("有多少？") == []


def test_covers_requires_two_hits_when_question_has_many_terms():
    terms = query_terms("齿轮断齿怎么诊断")
    assert not covers_terms("轴承故障的诊断步骤", terms)       # 只命中"诊断"一个词，不算
    assert covers_terms("齿轮断齿的诊断方法", terms)
    assert covers_terms("任何内容", [])                         # 没有主题词时不过滤


@pytest.mark.asyncio
async def test_question_without_answer_in_kb_returns_nothing(tmp_path):
    settings = Settings(_env_file=None, data_dir=tmp_path, offline_stream_delay=0)
    store = IndexStore(tmp_path / "index")
    embedder = EmbeddingService(settings)
    retrieval = RetrievalService(store, embedder, settings)
    docs = {
        "30": ("员工手册", "公司实行标准工时制。员工累计工作满 1 年不满 10 年的，年假 5 天。公司每年组织一次团建。"),
        "31": ("报销制度", "一线城市住宿每晚上限 600 元，公司报销需要提交发票，餐补每天 120 元。"),
    }
    for doc_id, (title, text) in docs.items():
        pieces = split_text(text, 200, 40)
        vectors = await embedder.embed(pieces)
        store.add_document("3", doc_id, title,
                           [(piece, tokenize(piece), vector) for piece, vector in zip(pieces, vectors)])

    assert await retrieval.search("3", "公司年会在哪里举办？", top_k=5) == []
    assert await retrieval.search("3", "公司有健身房吗", top_k=5) == []
    hits = await retrieval.search("3", "年假有多少天？", top_k=5)
    assert hits and hits[0].doc_id == "30"
    hits = await retrieval.search("3", "那餐补呢？", top_k=5)
    assert hits and hits[0].doc_id == "31"
