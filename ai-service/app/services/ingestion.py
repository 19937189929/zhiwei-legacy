"""文档解析流水线。

链路：RabbitMQ ``agent.ingest.task`` -> ``IngestWorker`` -> ``IngestionService.process``
-> 上报 Java 开始解析（``/processing``）-> 从 Java 下载原文 -> 抽取（扫描页 OCR）-> 切块 -> 向量化 -> 写本地索引
-> POST Java ``/internal/knowledge/documents/{id}/ingest-result`` 回传结果。
Java ``DocumentService.handleIngestResult`` 收到后更新 ``kb_document`` 状态，失败时安排重试。

每个阶段都经 ``/progress`` 上报进度，文档列表显示成进度条（扫描件逐页上报"识别第 i/n 页"）。
文件本身的问题（``PermanentIngestError``：没有文字、需要密码……）回传时带 ``retryable=False``，Java 直接置为失败。
"""
from __future__ import annotations

import asyncio
import logging
import time
import uuid
from dataclasses import dataclass, field
from pathlib import Path

from app.core.config import Settings
from app.schemas.chat import IngestTask
from app.services.embedder import EmbeddingService
from app.services import ocr
from app.services.extract import PermanentIngestError, extract_text
from app.services.provider import SecretError, decrypt_secret
from app.services.index_store import IndexStore

from typing import TYPE_CHECKING

if TYPE_CHECKING:
    from app.services.milvus_store import MilvusIndexStore
    from app.services.runtime_config import TenantConfigStore
from app.services.java_client import JavaClient, JavaServiceError
from app.services.chunker import prepare_text, split_document
from app.utils.text import truncate, tokenize

logger = logging.getLogger(__name__)

#: 各阶段在整体进度里的区间（百分比）。识别扫描页最耗时，给它最大的一段。
_STAGES = {"download": (2, 8), "extract": (8, 12), "ocr": (12, 70), "chunk": (70, 74), "embed": (74, 92),
           "index": (92, 98)}


class _Progress:
    """一篇文档的进度上报：阶段切换时立即上报，同一阶段内至多每秒一次。上报失败只记 debug，不影响解析。

    抽取在线程池里执行，回调经 ``run_coroutine_threadsafe`` 切回事件循环再发 HTTP。
    """

    def __init__(self, java: JavaClient, document_id: str):
        self._java = java
        self._document_id = document_id
        self._loop = asyncio.get_running_loop()
        self._stage = ""
        self._sent_at = 0.0

    async def report(self, stage: str, fraction: float, detail: str) -> None:
        now = time.monotonic()
        if stage == self._stage and now - self._sent_at < 1.0 and fraction < 1.0:
            return
        self._stage, self._sent_at = stage, now
        low, high = _STAGES.get(stage, (0, 100))
        percent = int(low + (high - low) * max(0.0, min(1.0, fraction)))
        try:
            await self._java.report_progress(self._document_id, stage, percent, detail)
        except Exception as exc:  # noqa: BLE001
            logger.debug("report progress failed doc=%s: %s", self._document_id, exc)

    def from_thread(self, stage: str, fraction: float, detail: str) -> None:
        """给线程池里的抽取函数用的同步回调。"""
        asyncio.run_coroutine_threadsafe(self.report(stage, fraction, detail), self._loop)


@dataclass
class RechunkJob:
    """一次重新切片任务的进度与结果（进程内保存，AI 服务重启即丢失；任务本身幂等，重跑即可）。

    status：``running`` 进行中 / ``succeeded`` 全部成功 / ``partial`` 有文档失败 / ``error`` 任务本身异常中断。
    """

    knowledge_base_id: str | None
    concurrency: int
    id: str = field(default_factory=lambda: uuid.uuid4().hex[:12])
    status: str = "running"
    total: int = 0
    processed: int = 0
    rechunked: int = 0
    failed: int = 0
    chunks_before: int = 0
    chunks_after: int = 0
    failures: list[dict] = field(default_factory=list)
    error: str | None = None
    started_at: float = field(default_factory=time.time)
    finished_at: float | None = None

    def to_dict(self) -> dict:
        elapsed = (self.finished_at or time.time()) - self.started_at
        return {
            "id": self.id, "status": self.status, "knowledgeBaseId": self.knowledge_base_id,
            "concurrency": self.concurrency, "total": self.total, "processed": self.processed,
            "rechunked": self.rechunked, "failed": self.failed,
            "chunksBefore": self.chunks_before, "chunksAfter": self.chunks_after,
            "failures": self.failures[:50], "error": self.error,
            "startedAt": self.started_at, "finishedAt": self.finished_at, "elapsedSeconds": round(elapsed, 1),
        }


class RechunkRunningError(RuntimeError):
    """已有重新切片任务在进行中。"""

    def __init__(self, job: RechunkJob):
        super().__init__(f"rechunk job {job.id} is running")
        self.job = job


class IngestionService:
    """文档解析流水线。

    Java 只负责调度与状态机，真正的抽取、切块、向量化在这里完成。
    处理结果通过内部 HTTP 回传，而不是 MQ：全文可达数 MB，不适合塞进消息体。

    协作对象：``JavaClient``（下载与回调）、``EmbeddingService``、``IndexStore``、
    ``TenantConfigStore``（向量化前激活文档所属企业的配置：每家企业接入的向量模型不同）。
    """

    def __init__(self, settings: Settings, embedder: EmbeddingService,
                 store: "IndexStore | MilvusIndexStore", java: JavaClient,
                 configs: "TenantConfigStore | None" = None):
        self._settings = settings
        self._embedder = embedder
        self._store = store
        self._java = java
        self._configs = configs
        # 重新切片后台任务：当前 / 最近一次的进度，以及 task 引用
        self._rechunk_job: RechunkJob | None = None
        self._rechunk_task: asyncio.Task | None = None

    async def process(self, task: IngestTask) -> None:
        """处理一条解析任务，不向外抛异常。

        开始：上报 Java 进入 PROCESSING；上报失败只记告警，不影响解析本身。
        成功：写入本地索引，回传 ``status=READY`` 及块数、字数、全文。
        失败：回传 ``status=FAILED`` 与错误原因，是否重试由 Java 根据 ``kb_document.attempts`` 决定。

        索引与 Java 状态保持一致：本地索引写入后，如果 READY 回调失败，先删除刚写入的索引再回传 FAILED，
        避免 Java 认为文档未就绪、本地却能检索到它的情况。

        副作用：调用 Java 三次（上报开始、下载、回调）；写本地索引文件。
        """
        logger.info("ingest start doc=%s kb=%s type=%s attempt=%s tenant=%s",
                    task.document_id, task.knowledge_base_id, task.file_type, task.attempt, task.tenant_id)
        await self._activate(task.tenant_id)
        await self._report_processing(task.document_id)
        progress = _Progress(self._java, task.document_id)
        indexed = False
        try:
            text = await self._load_text(task.document_id, task.file_type, task.file_name, progress)

            await progress.report("chunk", 0, "识别章节、切分段落")
            text, pieces = await asyncio.to_thread(self._split, text, task.file_type, task.file_name)
            if not pieces:
                raise PermanentIngestError("文档内容为空")

            await progress.report("embed", 0, f"生成向量（{len(pieces)} 个片段）")
            vectors, space = await self._embedder.embed_with_space(pieces)
            entries = []
            # 入库时预分词，检索时 BM25 直接读 tokens，不再对全库重复分词
            for piece, vector in zip(pieces, vectors):
                entries.append((piece, tokenize(piece), vector))

            title = _title_of(task.file_name)
            await progress.report("index", 0, "写入检索库")
            await asyncio.to_thread(
                self._store.add_document, task.knowledge_base_id, task.document_id, title, entries, space)
            indexed = True

            await self._java.report_ingest(
                task.document_id,
                status="READY",
                chunk_count=len(entries),
                char_count=len(text),
                full_text=truncate(text, self._settings.max_content_chars),
                # 解析阶段没有真实 token 计数，按字数一半粗估，仅用于统计展示
                tokens_used=len(text) // 2,
            )
            logger.info("ingest done doc=%s chunks=%s chars=%s",
                        task.document_id, len(entries), len(text))
        except PermanentIngestError as exc:
            # 文件本身的问题：重试也没用，告诉 Java 直接置为失败，让用户看到原因并处理（填密码、换文件）
            logger.info("ingest failed (file problem): doc=%s err=%s", task.document_id, exc)
            await self._rollback_index(task, indexed)
            await self._safe_report_failure(task.document_id, str(exc), retryable=False)
        except JavaServiceError as exc:
            # 下载或回调 Java 失败属于可预期的外部错误，只记一行 error，不打堆栈
            logger.error("ingest failed (java call): doc=%s err=%s", task.document_id, exc)
            await self._rollback_index(task, indexed)
            await self._safe_report_failure(task.document_id, str(exc))
        except Exception as exc:  # noqa: BLE001
            logger.exception("ingest failed doc=%s", task.document_id)
            await self._rollback_index(task, indexed)
            await self._safe_report_failure(task.document_id, str(exc))

    def start_rechunk(self, knowledge_base_id: str | None = None, concurrency: int = 4) -> RechunkJob:
        """在后台启动重新切片，立即返回任务（进度用 ``rechunk_status`` 查）。同一实例同时只允许一个任务。

        Raises:
            RechunkRunningError: 已有任务在进行中（两个任务同时覆盖同一批文档没有意义，还会加倍压向量服务）。
        """
        current = self._rechunk_job
        if current is not None and current.status == "running":
            raise RechunkRunningError(current)
        job = RechunkJob(knowledge_base_id, max(1, concurrency))
        self._rechunk_job = job

        async def run() -> None:
            try:
                await self.rechunk(knowledge_base_id, concurrency, job)
            except Exception as exc:  # noqa: BLE001
                logger.exception("rechunk job %s aborted", job.id)
                job.status = "error"
                job.error = str(exc)[:300]
                job.finished_at = time.time()

        # 持有 task 引用：只被事件循环弱引用的 task 可能在中途被垃圾回收
        self._rechunk_task = asyncio.create_task(run(), name=f"rechunk-{job.id}")
        return job

    def rechunk_status(self) -> RechunkJob | None:
        """当前或最近一次重新切片任务；本进程启动后还没跑过时为 None。"""
        return self._rechunk_job

    async def rechunk(self, knowledge_base_id: str | None = None, concurrency: int = 4,
                      job: RechunkJob | None = None) -> dict:
        """按当前的切片规则与参数，把已就绪的文档重新切分并写回向量库，再同步 Java 里的片段数。

        什么时候用：改了切片规则（``chunker``）、``CHUNK_SIZE`` / ``CHUNK_OVERLAP``、领域词典，或换了向量模型之后。
        新上传的文档自动按新规则切；已就绪的文档不会重新解析（解析回调对 READY 文档幂等忽略），要靠这里。

        每页 100 篇，页内最多 ``concurrency`` 篇并发（下载、抽取、写向量库都是 IO，接在线向量模型时并发收益最大）；
        篇与篇互不影响：一篇失败只记下来，其他照常。向量库按文档整篇覆盖写入（先写后删），
        处理期间旧切片一直可检索，不会出现检索空窗。

        Args:
            knowledge_base_id: 只处理这个知识库；为空处理全平台。
            concurrency: 同时处理的文档数。
            job: 进度对象，后台任务传入以便边跑边查；直接调用时为空。

        Returns:
            ``{total, processed, rechunked, failed, chunksBefore, chunksAfter, failures: [{documentId, error}], ...}``。
        """
        job = job or RechunkJob(knowledge_base_id, max(1, concurrency))
        semaphore = asyncio.Semaphore(max(1, concurrency))

        async def one(doc: dict) -> None:
            async with semaphore:
                try:
                    # gather 给每篇文档建一个任务：在这里激活的企业配置只影响这一篇
                    await self._activate(doc.get("tenantId"))
                    count = await self._rechunk_one(doc)
                except Exception as exc:  # noqa: BLE001
                    logger.warning("rechunk failed doc=%s: %s", doc.get("id"), exc)
                    job.failed += 1
                    job.failures.append({"documentId": doc.get("id"), "error": str(exc)[:300]})
                else:
                    # 单事件循环：计数器在 await 之间修改，不需要加锁
                    job.rechunked += 1
                    job.chunks_before += int(doc.get("chunkCount") or 0)
                    job.chunks_after += count
                finally:
                    job.processed += 1

        page = 1
        while True:
            data = await self._java.ready_documents(page, 100, knowledge_base_id)
            records = data.get("records") or []
            job.total = max(int(data.get("total") or 0), job.processed + len(records))
            await asyncio.gather(*(one(doc) for doc in records))
            if len(records) < 100 or page * 100 >= int(data.get("total") or 0):
                break
            page += 1
        job.total = job.processed
        job.status = "partial" if job.failed else "succeeded"
        job.finished_at = time.time()
        result = job.to_dict()
        logger.info("rechunk done total=%s rechunked=%s failed=%s chunks %s -> %s in %ss", job.total,
                    job.rechunked, job.failed, job.chunks_before, job.chunks_after, result["elapsedSeconds"])
        return result

    async def _rechunk_one(self, doc: dict) -> int:
        """重新切分一篇文档：下载原文 -> 抽取 -> 清洗、切块 -> 向量化 -> 覆盖写入 -> 同步片段数和全文。返回新的片段数。"""
        document_id, kb_id = str(doc["id"]), str(doc["knowledgeBaseId"])
        text = await self._load_text(document_id, doc.get("fileType") or "", doc.get("fileName") or "", None)
        text, pieces = await asyncio.to_thread(self._split, text, doc.get("fileType") or "", doc.get("fileName") or "")
        if not pieces:
            raise ValueError("重新切分后没有内容，保留原有切片")
        vectors, space = await self._embedder.embed_with_space(pieces)
        entries = [(piece, tokenize(piece), vector) for piece, vector in zip(pieces, vectors)]
        await asyncio.to_thread(self._store.add_document, kb_id, document_id,
                                _title_of(doc.get("fileName") or ""), entries, space)
        # 全文一起回传：切分策略可能改了版面清洗（PDF 去页眉页脚），Java 据此重写落盘全文和 ES 索引
        await self._java.update_chunk_count(document_id, len(entries),
                                            truncate(text, self._settings.max_content_chars))
        return len(entries)

    def _split(self, text: str, file_type: str, file_name: str) -> tuple[str, list[str]]:
        """版面清洗 + 按配置的策略切分，返回 (清洗后的全文, 切片)。同步阻塞，由调用方放线程池。"""
        strategy = self._settings.chunk_strategy
        paged = (file_type or file_name.rsplit(".", 1)[-1]).lower() == "pdf"
        text = prepare_text(text, strategy, paged=paged)
        return text, split_document(text, self._settings.chunk_size, self._settings.chunk_overlap, strategy)

    async def _load_text(self, document_id: str, file_type: str, file_name: str, progress: _Progress | None) -> str:
        """下载原文并抽取文字。加密 PDF 的打开密码随原文一起取到（密文），在这里解密，只留在内存里。

        Raises:
            PermanentIngestError: 文件本身的问题。
            JavaServiceError: 下载失败（可重试）。
        """
        if progress is not None:
            await progress.report("download", 0, "下载原文")
        data, password_cipher = await self._java.download_original(document_id)
        password = None
        if password_cipher:
            try:
                password = decrypt_secret(password_cipher, self._settings.internal_token)
            except SecretError as exc:
                raise PermanentIngestError("保存的 PDF 打开密码无法解密（INTERNAL_TOKEN 可能已更换），请重新填写") from exc
        if progress is not None:
            await progress.report("extract", 0, "提取文字")
        settings = self._settings
        # OCR 引擎第一次加载要一两秒，也放进线程池
        use_ocr = settings.ocr_enabled and await asyncio.to_thread(ocr.available)
        # 抽取、OCR 是 CPU 密集的同步代码，放线程池避免阻塞事件循环（会卡住同进程的 SSE 问答）
        return await asyncio.to_thread(
            extract_text, data, file_type, file_name, password=password,
            ocr=ocr.recognize if use_ocr else None, ocr_max_pages=settings.ocr_max_pages,
            ocr_scale=settings.ocr_render_scale, ocr_min_chars=settings.ocr_min_page_chars,
            on_progress=progress.from_thread if progress is not None else None)

    async def _activate(self, tenant_id: str | None) -> None:
        """激活文档所属企业的配置，之后的向量化用这家企业的向量模型；没有企业时用内置本地向量。"""
        if self._configs is not None:
            await self._configs.activate(tenant_id)

    async def _report_processing(self, document_id: str) -> None:
        """上报开始解析。只影响列表上的状态展示，失败时继续解析，不让一次上报失败浪费一次重试机会。"""
        try:
            await self._java.report_processing(document_id)
        except Exception as exc:  # noqa: BLE001
            logger.warning("report processing failed doc=%s err=%s", document_id, exc)

    async def _rollback_index(self, task: IngestTask, indexed: bool) -> None:
        """失败时删除本次已写入的索引。只有 READY 回调失败才会走到 indexed=True 的分支。"""
        if indexed:
            await self.delete_document(task.document_id, task.knowledge_base_id)

    async def delete_document(self, document_id: str, knowledge_base_id: str, strict: bool = False) -> None:
        """删除文档的索引。

        Args:
            strict: True 时删除失败向外抛出，由调用方重试（删除事件的消费者）；
                False 时只记日志（解析失败后的回滚，残留由定期对账兜底清理）。

        删除不能"失败了就算了"：已删除文档的向量还留在检索库里，就会继续被检索出来、被回答引用。
        """
        try:
            await asyncio.to_thread(self._store.delete_document, knowledge_base_id, document_id)
            logger.info("index removed doc=%s kb=%s", document_id, knowledge_base_id)
        except Exception:  # noqa: BLE001
            logger.exception("remove index failed doc=%s", document_id)
            if strict:
                raise

    async def _safe_report_failure(self, document_id: str, message: str, retryable: bool = True) -> None:
        """回传失败状态；回传本身失败时只记日志，Java 侧的文档状态因此不会被更新。"""
        try:
            # 截到 450 字：Java 侧会再截到 400 存入 kb_document.error_message
            await self._java.report_ingest(
                document_id, status="FAILED", error_message=truncate(message, 450), retryable=retryable)
        except Exception:  # noqa: BLE001
            logger.exception("report ingest failure failed doc=%s", document_id)


def _title_of(file_name: str) -> str:
    """文件名去掉目录和最后一个扩展名作为标题，如 ``a/差旅制度.v2.pdf`` -> ``差旅制度.v2``。"""
    name = Path(file_name or "").name
    stem, dot, _ = name.rpartition(".")
    # 无扩展名（dot 为空）时 rpartition 把全名放在最后一段，因此回退到 name；
    # ".env" 这类只有扩展名的文件 stem 为空，最终回退到默认标题
    return (stem if dot else name) or "未命名文档"
