"""FastAPI 应用入口。

负责组装中间件、路由和生命周期：启动时拉起 RabbitMQ 消费者并向 Nacos 注册，关闭时依次
注销实例、停止消费者、释放调用 Java 的 HTTP 连接池。uvicorn 以 ``app.main:app`` 加载本模块。
另外在 ``/mcp`` 挂载 MCP Server（见 ``app.mcp_server``），供外部 AI 助手用个人访问令牌接入知识库工具。
"""
from __future__ import annotations

import logging
import uuid
from contextlib import asynccontextmanager

from fastapi import FastAPI, Request
from prometheus_client import make_asgi_app
from starlette.middleware.base import BaseHTTPMiddleware

from app.api import agent, config, health, index
from app.container import container
from app.core.config import settings
from app.core.logging import set_request_id, setup_logging

# 注意执行时机晚于上面的 import：container 构建期间产生的日志（如运行时配置文件损坏的告警）
# 还没有套用这里的统一格式。
setup_logging(settings.log_level)
logger = logging.getLogger(__name__)


class RequestIdMiddleware(BaseHTTPMiddleware):
    """接收 Java 传下来的 requestId，保证一条链路在 Java 日志与 Python 日志里能对上。

    协作对象：``app.core.logging`` 的 contextvar；``JavaClient`` 回调 Java 时会把同一个
    requestId 再带回去，形成 Java -> Python -> Java 的完整链路。
    """

    async def dispatch(self, request: Request, call_next):
        """读取或生成 ``X-Request-Id``，写入日志上下文，并原样回写到响应头。"""
        # Java 未传时生成 16 位短 ID，只用于本服务日志定位
        request_id = request.headers.get("X-Request-Id") or uuid.uuid4().hex[:16]
        set_request_id(request_id)
        response = await call_next(request)
        response.headers["X-Request-Id"] = request_id
        return response


@asynccontextmanager
async def lifespan(app: FastAPI):
    """应用生命周期。

    启动：后台启动 MQ 消费任务与 Nacos 注册/心跳（都不阻塞启动，连不上会在后台重试）。
    关闭：先从 Nacos 注销，让 Java 尽快停止把新请求路由过来；再停消费者，避免关闭过程中
    还在处理消息并回调 Java；最后关 Java HTTP 客户端。
    """
    logger.info("zhiwei ai service starting, model services are configured per tenant")
    await container.worker.start()
    await container.discovery.start()
    await container.reconciler.start()
    try:
        async with container.mcp.run():
            yield
    finally:
        await container.reconciler.stop()
        await container.discovery.stop()
        await container.worker.stop()
        await container.java.close()
        await container.llm.aclose()
        await container.embedder.aclose()
        await container.discovery.close()
        logger.info("zhiwei ai service stopped")


app = FastAPI(
    title="Zhiwei AI Service",
    version="1.0.0",
    description="文档解析、混合检索与 Agent 流式问答",
    lifespan=lifespan,
)
app.add_middleware(RequestIdMiddleware)
app.include_router(health.router)
app.include_router(agent.router)
app.include_router(config.router)
app.include_router(index.router)
# 挂在 /mcp：MCP 客户端 POST /mcp；不加尾斜杠，否则 Starlette 的 Mount 会对 /mcp 返回 307 重定向
app.add_route("/mcp", container.mcp, methods=["GET", "POST", "DELETE"], include_in_schema=False)
# Prometheus 抓取入口：只在容器网络内可达（Nginx 只转发 /mcp），与 /health 一样不需要内部令牌
app.mount("/metrics", make_asgi_app())
