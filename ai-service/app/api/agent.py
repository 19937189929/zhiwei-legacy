"""问答接口。

链路位置：浏览器 -> Java 聊天服务 ChatService -> 本接口；Java 收到 SSE 后逐帧转发给浏览器，
同时累积 token 落库、读取 usage 扣减配额。
"""
from __future__ import annotations

import logging

from fastapi import APIRouter, Depends
from fastapi.responses import StreamingResponse

from app.container import container
from app.core.identity import set_identity
from app.core.security import require_internal_token
from app.schemas.chat import AgentRequest
from app.utils.sse import sse

logger = logging.getLogger(__name__)

router = APIRouter(prefix="/v1", tags=["agent"], dependencies=[Depends(require_internal_token)])


@router.post("/agent/stream")
async def agent_stream(request: AgentRequest) -> StreamingResponse:
    """SSE 流式问答。

    Java 会把每个事件原样转发给浏览器：
    step / token / citations / usage / error。
    ``done`` 事件 Java 会吞掉，由 Java 自己在落库后统一发结束信号。

    Args:
        request: Java ``AgentStreamRequest`` 的 JSON，字段见 ``AgentRequest``。

    Returns:
        ``text/event-stream`` 响应。HTTP 状态码总是 200，业务失败通过 ``error`` 事件表达。
    """
    async def generate():
        # 在生成器内部设置：StreamingResponse 在自己的任务里迭代生成器，在外面设置的值到不了这里
        set_identity(request.user_id, request.tenant_id)
        try:
            async for event, data in container.agent.stream(request):
                yield sse(event, data)
        except Exception as exc:  # noqa: BLE001
            # 响应头已经发出，无法再改状态码，只能补一帧 error 让 Java 把消息标记为失败
            logger.exception("agent stream crashed conversation=%s", request.conversation_id)
            yield sse("error", {"message": f"服务异常：{exc}"})

    return StreamingResponse(
        generate(),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            # 关闭 Nginx 代理缓冲，否则 token 会被攒成大块才下发，失去流式效果
            "X-Accel-Buffering": "no",
        },
    )
