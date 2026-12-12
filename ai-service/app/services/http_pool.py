"""调用企业模型服务（对话、向量）共用的 HTTP 连接池。

每次调用都新建 ``httpx.AsyncClient`` 的话，每次都要重新做 TCP + TLS 握手：中转站多在境外，一次握手约 0.5 秒，
一轮问答（工具规划 + 生成 + 问题向量化）要白付三次。复用一个客户端，连接保持在池里。

``httpx.AsyncClient`` 绑定创建它的事件循环；单测每个用例一个新循环，所以按事件循环各存一个。
"""
from __future__ import annotations

import asyncio

import httpx

#: 空闲连接保留多久：问答之间的间隔通常在一分钟内
_KEEPALIVE_SECONDS = 90.0


class HttpPool:
    """按事件循环缓存 ``httpx.AsyncClient``。请求级超时由调用方逐次传入。"""

    def __init__(self, timeout: float):
        self._timeout = timeout
        self._clients: dict[asyncio.AbstractEventLoop, httpx.AsyncClient] = {}

    def client(self) -> httpx.AsyncClient:
        loop = asyncio.get_running_loop()
        client = self._clients.get(loop)
        if client is None or client.is_closed:
            # 已经关闭的事件循环留下的客户端没法再用，也没法再关闭，直接丢掉
            self._clients = {key: value for key, value in self._clients.items() if not key.is_closed()}
            client = httpx.AsyncClient(
                timeout=self._timeout,
                limits=httpx.Limits(max_connections=100, max_keepalive_connections=20,
                                    keepalive_expiry=_KEEPALIVE_SECONDS))
            self._clients[loop] = client
        return client

    async def aclose(self) -> None:
        """关闭当前事件循环上的客户端（应用退出时调用）。"""
        client = self._clients.pop(asyncio.get_running_loop(), None)
        if client is not None:
            await client.aclose()
