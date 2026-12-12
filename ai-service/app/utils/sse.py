"""SSE（Server-Sent Events）帧编码。"""
from __future__ import annotations

from typing import Any


def sse(event: str, data: Any) -> str:
    """拼一条 SSE 帧。

    data 统一序列化为单行 JSON；含换行会破坏 SSE 协议，而 json.dumps 默认不会输出裸换行。

    Args:
        event: 事件名，如 ``step`` / ``token`` / ``citations`` / ``usage`` / ``error`` / ``done``。
        data: 可 JSON 序列化的负载。

    Returns:
        形如 ``event: token\\ndata: {"delta":"..."}\\n\\n`` 的字符串。
    """
    import json

    # ensure_ascii=False 让中文按 UTF-8 原样输出，体积约为 \uXXXX 转义的一半
    payload = json.dumps(data, ensure_ascii=False, separators=(",", ":"))
    # 帧格式：event 行 + data 行 + 空行；空行是帧结束标志，缺了浏览器/WebClient 不会派发事件
    return f"event: {event}\ndata: {payload}\n\n"
