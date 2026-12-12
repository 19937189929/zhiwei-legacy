"""身份透传：Agent 回调 Java 内部接口时必须带上提问用户的租户与用户 ID。"""
from __future__ import annotations

import asyncio

import httpx

from app.core.config import Settings
from app.core.identity import identity_headers, set_identity
from app.services.java_client import JavaClient


def _client(handler):
    settings = Settings(_env_file=None, nacos_enabled=False,
                        java_knowledge_url="http://k.test", java_chat_url="http://c.test",
                        java_user_url="http://u.test")
    client = JavaClient(settings)
    client._client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    return client


async def test_tool_calls_forward_tenant_and_user_headers():
    seen = {}

    def handler(request):
        seen.update(request.headers)
        return httpx.Response(200, json={"code": 0, "data": []})

    client = _client(handler)
    set_identity("2001", "2")
    await client.list_knowledge_bases("2001")

    assert seen["x-tenant-id"] == "2"
    assert seen["x-user-id"] == "2001"
    assert seen["x-internal-token"]


async def test_concurrent_requests_do_not_leak_identity():
    """同一个 JavaClient 被两个并发问答共享：每个任务只带自己的租户。"""
    captured: list[tuple[str, str]] = []

    def handler(request):
        captured.append((request.headers.get("x-user-id"), request.headers.get("x-tenant-id")))
        return httpx.Response(200, json={"code": 0, "data": []})

    client = _client(handler)

    async def ask(user_id, tenant_id):
        set_identity(user_id, tenant_id)
        await asyncio.sleep(0)
        await client.list_knowledge_bases(user_id)

    await asyncio.gather(ask("u-acme", "2"), ask("u-zhiwei", "1"))
    assert sorted(captured) == [("u-acme", "2"), ("u-zhiwei", "1")]


def test_no_identity_means_no_headers():
    """解析任务等没有用户的回调不带身份头（Java 侧按系统上下文处理）。"""
    async def run():
        set_identity(None, None)
        return identity_headers()

    assert asyncio.run(run()) == {}
