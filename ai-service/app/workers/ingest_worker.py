"""RabbitMQ 消费者。

链路位置：Java 知识服务 ``KnowledgeEventPublisher`` 投递消息 -> 本模块消费 -> ``IngestionService``。
拓扑定义见 Java ``MqConstants`` / ``IngestMqConfig``：

    agent.direct --ingest.task-->      agent.ingest.task       （本服务消费）
    agent.direct --document.deleted--> agent.document.deleted  （本服务消费）
    agent.dlx    --ingest.dead-->      agent.ingest.dead       （Java 消费，标记失败）
"""
from __future__ import annotations

import asyncio
import json
import logging

from app.core.config import Settings
from app.core.logging import set_request_id
from app.schemas.chat import IngestTask
from app.services.ingestion import IngestionService

logger = logging.getLogger(__name__)


class IngestWorker:
    """RabbitMQ 消费者。

    只消费两类消息：
    - agent.ingest.task：Java 投递的解析任务；
    - agent.document.deleted：文档删除后清理本地向量索引。

    队列参数必须与 Java 的 IngestMqConfig 完全一致（DLX、routing key），否则声明会冲突。
    消费异常一律在业务层消化并回传失败，消息正常 ack，重试由 Java 控制，避免毒消息死循环。

    Attributes:
        connected: 是否已完成声明并开始消费，供 ``/health`` 展示。
            connect_robust 在后台自动重连期间该值不会变为 False。
    """

    def __init__(self, settings: Settings, ingestion: IngestionService):
        self._settings = settings
        self._ingestion = ingestion
        # 后台消费任务，rabbitmq_enabled=false 时保持 None
        self._task: asyncio.Task | None = None
        # stop() 置位后，重连循环不再发起新连接
        self._stopping = False
        self._connection = None
        self.connected = False

    async def start(self) -> None:
        """在后台启动消费循环并立即返回，不等待连接建立，MQ 不可用不会阻塞应用启动。"""
        if not self._settings.rabbitmq_enabled:
            logger.info("rabbitmq worker disabled")
            return
        self._task = asyncio.create_task(self._run_forever(), name="ingest-worker")
        logger.info("ingest worker starting")

    async def stop(self) -> None:
        """关闭连接并取消后台任务。正在处理的消息会被中断。"""
        self._stopping = True
        if self._connection is not None:
            try:
                await self._connection.close()
            except Exception:  # noqa: BLE001
                pass
        if self._task is not None:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass
        self.connected = False
        logger.info("ingest worker stopped")

    async def _run_forever(self) -> None:
        """连接、声明拓扑、开始消费，然后一直挂起。

        外层 while 处理的是"首次连接失败 / 声明失败"这类 connect_robust 不负责的情况，
        每 5 秒重试一次；连上之后的断线由 connect_robust 在内部自动重连并恢复消费者。
        """
        try:
            import aio_pika
        except ImportError:
            logger.error("aio_pika not installed, ingest worker disabled")
            return

        while not self._stopping:
            try:
                connection = await aio_pika.connect_robust(self._settings.rabbitmq_url)
                self._connection = connection
                async with connection:
                    channel = await connection.channel()
                    # 一次只取一条：解析是 CPU/内存密集任务，多取只会在本地排队，
                    # 也会让多实例部署时任务分配不均
                    await channel.set_qos(prefetch_count=1)

                    # 交换机与队列都是幂等声明：参数与已存在的一致则无操作，不一致则报 PRECONDITION_FAILED
                    exchange = await channel.declare_exchange(
                        self._settings.exchange, aio_pika.ExchangeType.DIRECT, durable=True)
                    dead_exchange = await channel.declare_exchange(
                        self._settings.dead_letter_exchange, aio_pika.ExchangeType.DIRECT, durable=True)

                    # 参数必须与 Java IngestMqConfig.ingestTaskQueue 完全相同（durable + DLX + 死信路由键），
                    # 多一个或少一个参数，后启动的一方声明都会失败
                    task_queue = await channel.declare_queue(
                        self._settings.ingest_queue,
                        durable=True,
                        arguments={
                            "x-dead-letter-exchange": self._settings.dead_letter_exchange,
                            "x-dead-letter-routing-key": self._settings.dead_letter_routing_key,
                        },
                    )
                    await task_queue.bind(exchange, routing_key="ingest.task")

                    # 删除事件队列由本服务（消费者）声明，Java 侧没有定义，无 DLX
                    deleted_queue = await channel.declare_queue(
                        self._settings.document_deleted_queue, durable=True)
                    await deleted_queue.bind(exchange, routing_key="document.deleted")

                    await task_queue.consume(self._on_ingest)
                    await deleted_queue.consume(self._on_deleted)
                    self.connected = True
                    logger.info("ingest worker connected, queue=%s", self._settings.ingest_queue)
                    # 永不完成的 Future：让协程挂起在 async with 内保持连接，直到 stop() 取消任务
                    await asyncio.Future()
            except asyncio.CancelledError:
                raise
            except Exception as exc:  # noqa: BLE001
                self.connected = False
                logger.error("rabbitmq connection lost: %s; retry in 5s", exc)
                if self._stopping:
                    return
                await asyncio.sleep(5)

    async def _on_ingest(self, message) -> None:
        """处理一条解析任务。

        ``requeue=False``：若有异常逃出上下文，消息被 reject 且不重新入队，经 DLX 进入
        ``agent.ingest.dead``，由 Java 标记失败；重新入队会让同一条坏消息被立刻再次投递，形成死循环。
        ``ignore_processed=True``：消息已被手动 ack/reject 时退出上下文不再重复确认。
        业务异常在内部全部捕获，正常情况下消息总是被 ack，重试由 Java 通过 ``ingest.retry`` 延迟队列发起。
        """
        async with message.process(requeue=False, ignore_processed=True):
            try:
                payload = json.loads(message.body)
                task = IngestTask.model_validate(payload)
                # MQ 消息没有 HTTP 头，requestId 从消息体中恢复，回调 Java 时再带回去
                set_request_id(task.request_id)
                await self._ingestion.process(task)
            except Exception:  # noqa: BLE001
                # 只有消息本身格式错误会走到这里（process 内部不抛异常），记录后丢弃
                logger.exception("bad ingest message")

    async def _on_deleted(self, message) -> None:
        """处理文档删除事件：从检索库删除这篇文档的切块。消息体对应 Java ``DocumentDeletedEvent``。

        格式错误的消息直接丢弃；删除本身失败（检索库暂时不可用）则等待后重新入队，直到删除成功。
        原来失败只记日志就确认消费：检索库恢复后，已删除文档的内容仍然会被检索出来、被回答引用。
        """
        try:
            payload = json.loads(message.body)
            document_id = str(payload.get("documentId") or "")
            kb_id = str(payload.get("knowledgeBaseId") or "")
        except Exception:  # noqa: BLE001
            logger.exception("bad document.deleted message")
            await message.reject(requeue=False)
            return
        if not document_id or not kb_id:
            await message.ack()
            return
        try:
            await self._ingestion.delete_document(document_id, kb_id, strict=True)
        except Exception:  # noqa: BLE001
            # 退避后重新入队：检索库不可用期间每 5 秒重试一次，只阻塞这一个消费者，不影响解析任务
            logger.warning("delete index failed, will retry doc=%s", document_id)
            await asyncio.sleep(self._settings.delete_retry_delay_seconds)
            await message.nack(requeue=True)
            return
        await message.ack()
