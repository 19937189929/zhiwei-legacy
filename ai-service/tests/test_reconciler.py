"""检索库对账与删除事件的失败处理。"""
import asyncio
import json
import os
import uuid

import numpy as np
import pytest

from app.core.config import Settings
from app.services.reconciler import IndexReconciler
from app.workers.ingest_worker import IngestWorker


class FakeStore:
    def __init__(self, documents):
        self.documents = dict(documents)
        self.deleted = []

    def list_documents(self):
        return dict(self.documents)

    def delete_document(self, kb_id, doc_id):
        self.deleted.append((kb_id, doc_id))
        self.documents.pop(doc_id, None)


class FakeJava:
    def __init__(self, live=None, fail=False):
        self.live = set(live or [])
        self.fail = fail
        self.calls = 0

    async def live_documents(self, ids):
        self.calls += 1
        if self.fail:
            raise RuntimeError("java down")
        return {i for i in ids if i in self.live}


@pytest.mark.asyncio
async def test_reconcile_removes_only_documents_java_no_longer_has():
    store = FakeStore({"1": "10", "2": "10", "3": "11"})
    result = await IndexReconciler(store, FakeJava(live={"1", "3"}), 3600, 0).reconcile_once()
    assert result == {"checked": 3, "removed": 1}
    assert store.deleted == [("10", "2")]


@pytest.mark.asyncio
async def test_reconcile_never_deletes_when_java_is_unavailable():
    """Java 不可用时宁可不清理，也不能把"问不到"当成"已删除"。"""
    store = FakeStore({"1": "10"})
    with pytest.raises(RuntimeError):
        await IndexReconciler(store, FakeJava(fail=True), 3600, 0).reconcile_once()
    assert store.deleted == []


@pytest.mark.asyncio
async def test_reconcile_batches_requests():
    store = FakeStore({str(i): "10" for i in range(2500)})
    java = FakeJava(live={str(i) for i in range(2500)})
    await IndexReconciler(store, java, 3600, 0).reconcile_once()
    assert java.calls == 3


class FakeMessage:
    def __init__(self, body):
        self.body = body
        self.outcome = None

    async def ack(self):
        self.outcome = "ack"

    async def nack(self, requeue=True):
        self.outcome = f"nack(requeue={requeue})"

    async def reject(self, requeue=False):
        self.outcome = f"reject(requeue={requeue})"


class FlakyIngestion:
    def __init__(self, fail):
        self.fail = fail

    async def delete_document(self, document_id, kb_id, strict=False):
        if self.fail:
            raise RuntimeError("milvus down")


def _worker(fail):
    settings = Settings(_env_file=None, delete_retry_delay_seconds=0)
    return IngestWorker(settings, FlakyIngestion(fail))


@pytest.mark.asyncio
async def test_deleted_event_is_requeued_when_index_store_is_down():
    message = FakeMessage(json.dumps({"documentId": "1", "knowledgeBaseId": "2"}).encode())
    await _worker(fail=True)._on_deleted(message)
    assert message.outcome == "nack(requeue=True)"


@pytest.mark.asyncio
async def test_deleted_event_is_acked_after_successful_delete_and_bad_messages_are_dropped():
    ok = FakeMessage(json.dumps({"documentId": "1", "knowledgeBaseId": "2"}).encode())
    await _worker(fail=False)._on_deleted(ok)
    assert ok.outcome == "ack"
    bad = FakeMessage(b"not json")
    await _worker(fail=False)._on_deleted(bad)
    assert bad.outcome == "reject(requeue=False)"


@pytest.mark.asyncio
async def test_milvus_list_documents_against_real_milvus():
    from app.services.milvus_store import MilvusIndexStore

    uri = os.environ.get("MILVUS_URI", "http://127.0.0.1:19530")
    prefix = f"zwtest_{uuid.uuid4().hex[:8]}"
    store = MilvusIndexStore(uri, prefix=prefix)
    if store.status() != "ok":
        pytest.skip("Milvus 不可用")
    try:
        vector = np.ones(4, dtype=np.float32) / 2
        store.add_document("201", "9001", "a", [("第一段", [], vector), ("第二段", [], vector)], "local-hash-4")
        store.add_document("202", "9002", "b", [("内容", [], vector)], "local-hash-4")
        assert await asyncio.to_thread(store.list_documents) == {"9001": "201", "9002": "202"}
    finally:
        client = store._get_client()
        for name in client.list_collections():
            if name.startswith(prefix + "_"):
                client.drop_collection(name)
