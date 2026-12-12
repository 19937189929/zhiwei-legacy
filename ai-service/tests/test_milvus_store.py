"""Milvus 索引后端。

纯函数（集合命名、RRF 融合）始终运行；读写测试连接真实 Milvus（``MILVUS_URI``，默认本机 19530），
连不上时整组跳过。每次运行使用随机集合前缀，结束后删除自己建的集合，不影响正在使用的索引。
"""
import os
import uuid

import numpy as np
import pytest

from app.core.config import Settings
from app.services.chunker import split_text
from app.services.embedder import LOCAL_SPACE, EmbeddingService
from app.services.milvus_store import MilvusIndexStore, collection_name
from app.services.retrieval import Candidate, RetrievalService, fuse
from app.utils.text import tokenize

MILVUS_URI = os.environ.get("MILVUS_URI", "http://127.0.0.1:19530")


def test_collection_name_per_vector_space():
    """每个向量空间一个集合，名字只含字母数字下划线并带维度。"""
    assert collection_name("zw_chunks", LOCAL_SPACE, 384) == "zw_chunks_local_hash_384"
    assert collection_name("zw_chunks", "remote:bge-m3", 1024) == "zw_chunks_remote_bge_m3_1024"
    assert collection_name("zw_chunks", "remote:text-embedding-3-small", 1536) == \
        "zw_chunks_remote_text_embedding_3_small_1536"


def test_fuse_rewards_chunks_hit_by_both_routes():
    """两路都命中的切块排在只被一路命中的前面；分数只看名次。"""
    a, b, c = (Candidate(f"d{i}-0", f"d{i}", f"t{i}", f"text{i}") for i in range(3))
    results = fuse([a, b], [c, b], limit=3)
    assert [r.chunk_id for r in results][0] == "d1-0"
    assert results[0].score == round(1 / 62 + 1 / 62, 4)
    assert {r.chunk_id for r in results} == {"d0-0", "d1-0", "d2-0"}
    assert len(fuse([a, b], [c], limit=1)) == 1
    assert fuse([], [], limit=5) == []


@pytest.fixture(scope="module")
def store():
    prefix = f"zwtest_{uuid.uuid4().hex[:8]}"
    instance = MilvusIndexStore(MILVUS_URI, prefix=prefix)
    if instance.status() != "ok":
        pytest.skip(f"Milvus 不可用：{MILVUS_URI}")
    yield instance
    client = instance._get_client()
    for name in client.list_collections():
        if name.startswith(prefix + "_"):
            client.drop_collection(name)


@pytest.fixture()
def settings(tmp_path):
    return Settings(_env_file=None, data_dir=tmp_path, offline_stream_delay=0)


async def _index(store, embedder, kb_id, doc_id, title, text, size=200):
    pieces = split_text(text, size, 40)
    vectors, space = await embedder.embed_with_space(pieces)
    store.add_document(kb_id, doc_id, title,
                       [(piece, tokenize(piece), vector) for piece, vector in zip(pieces, vectors)], space)
    return len(pieces)


POLICY = ("差旅报销需要提交出差申请单、交通票据、住宿发票。一线城市住宿标准为每晚六百元，二线城市为四百元。"
          "超出标准需要部门负责人审批。")
HANDBOOK = "公司年假按入职年限计算，满一年五天，满三年十天。请假需要在系统中提前申请，并同步直属主管。"
SALARY = "薪酬保密制度：员工薪酬属于机密信息，一线城市员工的住宿补贴并入薪酬发放，不得对外透露。"


@pytest.mark.asyncio
async def test_hybrid_search_isolated_by_kb_and_excludes(store, settings):
    """检索只返回目标知识库的切块；被排除的文档（读者看不到的密级）不出现、也不占名额。"""
    embedder = EmbeddingService(settings)
    retrieval = RetrievalService(store, embedder, settings)
    await _index(store, embedder, "101", "1001", "差旅制度", POLICY)
    await _index(store, embedder, "101", "1002", "休假制度", HANDBOOK)
    await _index(store, embedder, "101", "1003", "薪酬制度", SALARY)
    await _index(store, embedder, "102", "2001", "别的库的差旅制度", POLICY)

    results = await retrieval.search("101", "出差住宿标准是多少", top_k=5)
    assert results and results[0].doc_id == "1001"
    assert "住宿" in results[0].text
    assert all(r.doc_id in {"1001", "1002", "1003"} for r in results), "不能混入其他知识库的切块"

    hidden = await retrieval.search("101", "住宿", top_k=5, exclude={"1001"})
    assert hidden and all(r.doc_id != "1001" for r in hidden)
    assert any(r.doc_id == "1003" for r in hidden)

    # 多个知识库（没有绑定知识库的会话检索可读的全部）：kb_id in [...]，排除列表同样生效
    both = await retrieval.search(["101", "102"], "住宿", top_k=10, exclude={"1001"})
    assert {"2001", "1003"} <= {r.doc_id for r in both}
    assert "1001" not in {r.doc_id for r in both}


@pytest.mark.asyncio
async def test_reindex_shrinks_and_delete_removes(store, settings):
    """重新解析后切块变少，多出来的旧切块被删掉；删除文档后检索不到。"""
    embedder = EmbeddingService(settings)
    long_text = POLICY * 6
    first = await _index(store, embedder, "103", "3001", "长文档", long_text, size=200)
    assert first > 1 and store.count("103") == first

    second = await _index(store, embedder, "103", "3001", "长文档", POLICY, size=700)
    assert second == 1 and store.count("103") == 1

    store.delete_document("103", "3001")
    assert store.count("103") == 0
    assert await RetrievalService(store, embedder, settings).search("103", "住宿", top_k=3) == []


@pytest.mark.asyncio
async def test_reindex_in_another_space_moves_document(store, settings):
    """换了向量模型重新解析：文档出现在新空间的集合里，旧空间里的切块被删除；全文检索跨集合仍能命中。"""
    embedder = EmbeddingService(settings)
    await _index(store, embedder, "104", "4001", "差旅制度", POLICY)
    vector = np.ones(8, dtype=np.float32) / np.sqrt(8)
    store.add_document("104", "4001", "差旅制度", [(POLICY, [], vector)], "remote:fake-model")
    assert store.count("104") == 1
    names = {n for n in store._collections(refresh=True)}
    assert any(n.endswith("remote_fake_model_8") for n in names)

    # 问题用本地哈希向量化：向量一路查不到（空间不同），BM25 一路照样命中
    results = await RetrievalService(store, embedder, settings).search("104", "住宿标准", top_k=3)
    assert results and results[0].doc_id == "4001"


def test_rejects_unsafe_ids(store):
    with pytest.raises(ValueError):
        store.delete_document('1" or kb_id != "', "1")


async def test_collection_dropped_outside_is_recreated(store, settings):
    """集合在进程缓存之后被删（误删、数据卷重建）：检索跳过不报错，下一次写入重建集合并写入成功。"""
    embedder = EmbeddingService(settings)
    await _index(store, embedder, "105", "5001", "差旅制度", POLICY)
    name = collection_name(store._prefix, LOCAL_SPACE, 384)
    assert name in store._known
    store._get_client().drop_collection(name)

    # 缓存里还认为集合存在：检索不能因此失败
    assert await RetrievalService(store, embedder, settings).search("105", "住宿标准", top_k=3) == []

    await _index(store, embedder, "105", "5001", "差旅制度", POLICY)
    assert store.count("105") >= 1
    results = await RetrievalService(store, embedder, settings).search("105", "住宿标准", top_k=3)
    assert results and results[0].doc_id == "5001"
