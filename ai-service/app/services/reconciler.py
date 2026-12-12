"""检索库对账：清理已删除 / 已被取代文档的残留向量。

为什么需要：删除走的是"Java 发删除事件 -> 本服务删向量"，正常情况下足够；但仍有几种情况会漏删——
删除事件处理时检索库不可用且消息最终丢失、解析失败后回滚索引也失败、历史版本的手工数据修复等。
漏删的后果是已删除文档的内容继续被检索出来、被回答引用。对账是最后一道兜底：
定期列出检索库里的全部文档，分批问 Java "哪些还在用"，其余的删掉。

只把"已删除""已被取代"这两种终态判为失效；解析失败不算（用户可以重试，重试期间写入的新向量不能被误删）。
多实例同时对账没有问题：删除是幂等的，只是多做一次无用功。
"""
from __future__ import annotations

import asyncio
import logging

logger = logging.getLogger(__name__)

#: 每次问 Java 的文档数，与 Java 接口的上限一致
BATCH = 1000


class IndexReconciler:
    def __init__(self, store, java, interval_seconds: int, initial_delay_seconds: int):
        self._store = store
        self._java = java
        self._interval = interval_seconds
        self._initial_delay = initial_delay_seconds
        self._task: asyncio.Task | None = None

    async def start(self) -> None:
        if self._interval <= 0 or not hasattr(self._store, "list_documents"):
            logger.info("index reconciler disabled")
            return
        self._task = asyncio.create_task(self._loop(), name="index-reconciler")

    async def stop(self) -> None:
        if self._task is not None:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass

    async def _loop(self) -> None:
        await asyncio.sleep(self._initial_delay)
        while True:
            try:
                await self.reconcile_once()
            except asyncio.CancelledError:
                raise
            except Exception:  # noqa: BLE001
                # 检索库或 Java 暂时不可用：下一轮再试，不影响问答与解析
                logger.exception("index reconcile failed, will retry next round")
            await asyncio.sleep(self._interval)

    async def reconcile_once(self) -> dict[str, int]:
        """执行一轮对账，返回 ``{checked, removed}``。Java 不可用时抛出，不会误删。"""
        documents: dict[str, str] = await asyncio.to_thread(self._store.list_documents)
        ids = list(documents)
        removed = 0
        for start in range(0, len(ids), BATCH):
            batch = ids[start:start + BATCH]
            live = await self._java.live_documents(batch)
            for doc_id in batch:
                if doc_id not in live:
                    await asyncio.to_thread(self._store.delete_document, documents[doc_id], doc_id)
                    removed += 1
        if removed:
            logger.warning("index reconcile removed %s stale documents of %s", removed, len(ids))
        else:
            logger.info("index reconcile ok, %s documents checked", len(ids))
        return {"checked": len(ids), "removed": removed}
