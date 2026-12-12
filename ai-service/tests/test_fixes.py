"""覆盖 Java 客户端拆包、向量空间隔离、Token 估算、解析失败回滚索引这几处行为。"""
import asyncio

import httpx
import numpy as np
import pytest

from app.core.config import Settings
from app.schemas.chat import IngestTask
from app.services.embedder import LOCAL_SPACE, EmbeddingService
from app.services.index_store import IndexStore
from app.services.ingestion import IngestionService, RechunkRunningError
from app.services.java_client import JavaClient, JavaServiceError
from app.services.retrieval import RetrievalService
from app.utils.text import estimate_tokens, tokenize, truncate


@pytest.fixture()
def settings(tmp_path):
    return Settings(
        _env_file=None,
        data_dir=tmp_path,
        offline_stream_delay=0,
        java_knowledge_url="http://knowledge.test",
        java_chat_url="http://chat.test",
    )


def _client_with(settings, handler) -> JavaClient:
    """用 MockTransport 替换底层连接，记录请求地址并返回预设响应。"""
    client = JavaClient(settings)
    client._client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    return client


async def test_user_usage_goes_to_chat_service_and_unwraps_data(settings):
    seen = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(str(request.url))
        return httpx.Response(200, json={"code": 0, "message": "ok", "data": {"messages": 3}})

    usage = await _client_with(settings, handler).user_usage("42", 7)
    assert usage == {"messages": 3}
    assert seen == ["http://chat.test/internal/chat/usage/42?days=7"]


async def test_search_documents_unwraps_list_from_knowledge_service(settings):
    def handler(request: httpx.Request) -> httpx.Response:
        assert request.url.host == "knowledge.test"
        return httpx.Response(200, json={"code": 0, "data": [{"title": "差旅制度"}]})

    hits = await _client_with(settings, handler).search_documents("差旅", None)
    assert hits == [{"title": "差旅制度"}]


async def test_business_error_code_raises(settings):
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"code": 40400, "message": "文档不存在", "data": None})

    with pytest.raises(JavaServiceError, match="文档不存在"):
        await _client_with(settings, handler).search_documents("x", None)


def test_chunks_from_other_vector_space_get_no_vector_score(settings, tmp_path):
    """换过模型的旧索引不参与向量打分，只靠 BM25；同空间的块正常打分。"""
    from app.services.retrieval import _cosine_scores
    from app.services.index_store import ChunkRecord

    query = np.ones(4, dtype=np.float32) / 2
    same = ChunkRecord("a-0", "a", "A", 0, "x", query.copy(), ["x"], space="remote:m1")
    other = ChunkRecord("b-0", "b", "B", 0, "x", query.copy(), ["x"], space="remote:m0")
    scores = _cosine_scores([same, other], query, "remote:m1")
    assert scores[0] == pytest.approx(1.0)
    assert scores[1] == 0.0


def test_index_store_keeps_space_and_original_dimension(tmp_path):
    store = IndexStore(tmp_path / "index")
    vector = np.ones(1024, dtype=np.float32) / 32
    store.add_document("1", "2", "标题", [("内容", ["内容"], vector)], space="remote:bge-m3")
    chunk = store.load_chunks("1")[0]
    assert chunk.space == "remote:bge-m3"
    assert chunk.vector.size == 1024


def test_estimate_tokens_counts_chinese_higher_than_ascii():
    assert estimate_tokens("差旅报销") == 6          # 4 个汉字 * 1.5
    assert estimate_tokens("hello world") == 4      # 11 个字符 / 3.5 向上取整
    assert estimate_tokens("") == 0


def test_truncate_never_exceeds_limit():
    assert truncate("a" * 10, 5) == "aaaa…"
    assert len(truncate("a" * 10, 5)) == 5
    assert truncate("abc", 5) == "abc"


class _FlakyJava:
    """READY 回调失败、FAILED 回调成功的假客户端，用来验证失败后索引被回滚。"""

    def __init__(self):
        self.reports = []
        self.processing = []

    async def report_processing(self, document_id):
        self.processing.append(document_id)

    async def download_original(self, document_id):
        # 测试文档都没有打开密码
        return await self.download_document(document_id), ""

    async def download_document(self, document_id):
        return "差旅报销需要在出差结束后 30 天内提交。".encode("utf-8")

    async def report_ingest(self, document_id, *, status, **kwargs):
        self.reports.append(status)
        if status == "READY":
            raise JavaServiceError("Java 服务不可达")


async def test_ready_callback_failure_removes_written_index(settings):
    settings.ensure_dirs()
    store = IndexStore(settings.index_dir)
    java = _FlakyJava()
    service = IngestionService(settings, EmbeddingService(settings), store, java)
    task = IngestTask(document_id="9", knowledge_base_id="5", owner_id="1",
                      file_name="差旅.txt", file_type="txt")

    await service.process(task)

    assert java.processing == ["9"]
    assert java.reports == ["READY", "FAILED"]
    assert store.load_chunks("5") == []


async def test_offline_ingest_and_search_share_local_space(settings):
    settings.ensure_dirs()
    store = IndexStore(settings.index_dir)
    embedder = EmbeddingService(settings)
    vectors, space = await embedder.embed_with_space(["差旅报销流程"])
    assert space == LOCAL_SPACE
    store.add_document("7", "8", "差旅", [("差旅报销流程", tokenize("差旅报销流程"), vectors[0])], space)
    results = await RetrievalService(store, embedder, settings).search("7", "差旅报销")
    assert results and results[0].doc_id == "8"


class _RechunkJava:
    """重新切片用的假客户端：两页就绪文档，其中一篇下载失败。"""

    def __init__(self, docs, broken=()):
        self.docs = docs
        self.broken = set(broken)
        self.counts = {}
        self.texts = {}
        self.pages = []

    async def ready_documents(self, page, size=100, knowledge_base_id=None):
        self.pages.append(page)
        return {"records": self.docs[(page - 1) * size:page * size], "total": len(self.docs), "page": page, "size": size}

    async def download_original(self, document_id):
        # 测试文档都没有打开密码
        return await self.download_document(document_id), ""

    async def download_document(self, document_id):
        if document_id in self.broken:
            raise JavaServiceError("对象存储不可达")
        return ("## 一、报销时限\n差旅报销需要在出差结束后 30 天内提交。逾期需部门负责人审批。\n"
                "## 二、住宿标准\n一线城市每晚不超过 600 元。").encode("utf-8")

    async def update_chunk_count(self, document_id, chunk_count, full_text=None):
        self.counts[document_id] = chunk_count
        self.texts[document_id] = full_text


async def test_rechunk_overwrites_old_chunks_and_syncs_count(settings):
    settings.ensure_dirs()
    store = IndexStore(settings.index_dir)
    embedder = EmbeddingService(settings)
    # 旧切片：3 片，标题落在片尾（旧规则的缺陷）
    old = ["差旅报销需要在出差结束后 30 天内提交。\n## 二、住宿标准", "旧片二", "旧片三"]
    vectors, space = await embedder.embed_with_space(old)
    store.add_document("5", "9", "差旅", [(t, tokenize(t), v) for t, v in zip(old, vectors)], space)
    java = _RechunkJava([{"id": 9, "knowledgeBaseId": 5, "fileName": "差旅.md", "fileType": "md", "chunkCount": 3}])

    result = await IngestionService(settings, embedder, store, java).rechunk()

    texts = [c.text for c in store.load_chunks("5")]
    assert result["rechunked"] == 1 and result["failed"] == 0
    assert result["chunksBefore"] == 3 and result["chunksAfter"] == len(texts) == java.counts["9"]
    assert "旧片二" not in texts
    # 清洗后的全文一起回传，Java 据此重写落盘全文和 ES 索引
    assert "一线城市每晚不超过 600 元" in java.texts["9"]
    assert not any(t.rstrip().split("\n")[-1].startswith("#") for t in texts)


async def test_rechunk_failure_of_one_document_does_not_stop_others(settings):
    settings.ensure_dirs()
    store = IndexStore(settings.index_dir)
    docs = [{"id": i, "knowledgeBaseId": 5, "fileName": f"d{i}.md", "fileType": "md", "chunkCount": 1}
            for i in range(1, 151)]
    java = _RechunkJava(docs, broken={"7"})

    result = await IngestionService(settings, EmbeddingService(settings), store, java).rechunk()

    assert java.pages == [1, 2]
    assert result["total"] == 150 and result["rechunked"] == 149 and result["failed"] == 1
    assert result["failures"][0]["documentId"] == 7
    assert "7" not in java.counts and len(java.counts) == 149


async def test_ready_documents_and_chunk_count_requests(settings):
    seen = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append((request.method, str(request.url), request.content.decode()))
        return httpx.Response(200, json={"code": 0, "data": {"records": [], "total": 0}})

    client = _client_with(settings, handler)
    await client.ready_documents(2, 100, "5")
    await client.update_chunk_count("9", 4)
    await client.update_chunk_count("9", 4, "全文")

    assert seen[0][0] == "GET" and "/internal/knowledge/documents?" in seen[0][1]
    assert "status=READY" in seen[0][1] and "page=2" in seen[0][1] and "kbId=5" in seen[0][1]
    assert seen[1][0] == "POST" and seen[1][1].endswith("/internal/knowledge/documents/9/chunk-count")
    assert '"chunkCount":4' in seen[1][2].replace(" ", "") and "fullText" not in seen[1][2]
    assert '"fullText"' in seen[2][2]


class _SlowRechunkJava(_RechunkJava):
    """下载时停一下并记录同时在下载的篇数，用来验证并发上限与后台任务的中间状态。"""

    def __init__(self, docs, gate=None):
        super().__init__(docs)
        self.active = 0
        self.peak = 0
        self.gate = gate

    async def download_original(self, document_id):
        # 测试文档都没有打开密码
        return await self.download_document(document_id), ""

    async def download_document(self, document_id):
        self.active += 1
        self.peak = max(self.peak, self.active)
        try:
            if self.gate is not None:
                await self.gate.wait()
            else:
                await asyncio.sleep(0.01)
            return await super().download_document(document_id)
        finally:
            self.active -= 1


def _docs(n):
    return [{"id": i, "knowledgeBaseId": 5, "fileName": f"d{i}.md", "fileType": "md", "chunkCount": 1}
            for i in range(1, n + 1)]


async def test_rechunk_concurrency_is_bounded(settings):
    settings.ensure_dirs()
    java = _SlowRechunkJava(_docs(12))
    result = await IngestionService(settings, EmbeddingService(settings), IndexStore(settings.index_dir),
                                    java).rechunk(concurrency=3)
    assert result["rechunked"] == 12 and result["status"] == "succeeded"
    assert 1 < java.peak <= 3


async def test_background_rechunk_reports_progress_and_rejects_second_job(settings):
    settings.ensure_dirs()
    gate = asyncio.Event()
    java = _SlowRechunkJava(_docs(5), gate=gate)
    service = IngestionService(settings, EmbeddingService(settings), IndexStore(settings.index_dir), java)

    job = service.start_rechunk(concurrency=2)
    await asyncio.sleep(0.05)
    # 还没放行下载：任务在跑、总数已知、进度为 0
    running = service.rechunk_status().to_dict()
    assert running["status"] == "running" and running["total"] == 5 and running["processed"] == 0
    with pytest.raises(RechunkRunningError):
        service.start_rechunk()

    gate.set()
    await service._rechunk_task
    done = service.rechunk_status().to_dict()
    assert done["id"] == job.id and done["status"] == "succeeded"
    assert done["processed"] == done["rechunked"] == 5 and done["finishedAt"] is not None
    # 跑完之后可以再启动下一次
    assert service.start_rechunk().id != job.id
    await service._rechunk_task


async def test_background_rechunk_records_partial_and_error(settings):
    settings.ensure_dirs()
    java = _RechunkJava(_docs(3), broken={"2"})
    service = IngestionService(settings, EmbeddingService(settings), IndexStore(settings.index_dir), java)
    service.start_rechunk()
    await service._rechunk_task
    assert service.rechunk_status().status == "partial"

    class _Down(_RechunkJava):
        async def ready_documents(self, page, size=100, knowledge_base_id=None):
            raise JavaServiceError("知识服务不可达")

    service = IngestionService(settings, EmbeddingService(settings), IndexStore(settings.index_dir), _Down([]))
    service.start_rechunk()
    await service._rechunk_task
    status = service.rechunk_status().to_dict()
    assert status["status"] == "error" and "知识服务不可达" in status["error"]
