"""Nacos 注册、心跳、发现（轮询 + 缓存 + 回退静态地址）。网络全部由 httpx.MockTransport 模拟。"""
import json

import httpx
import pytest

from app.core.config import Settings
from app.services.discovery import CACHE_SECONDS, CHAT_SERVICE, KNOWLEDGE_SERVICE, USER_SERVICE, NacosDiscovery
from app.services.java_client import JavaClient


class FakeClock:
    def __init__(self):
        self.now = 1000.0

    def __call__(self):
        return self.now


def make_settings(**overrides):
    values = dict(
        _env_file=None,
        nacos_enabled=True,
        nacos_server_addr="nacos.test:8848",
        register_ip="10.0.0.9",
        register_port=8000,
        java_knowledge_url="http://static-knowledge:8082",
        java_chat_url="http://static-chat:8083",
        java_user_url="http://static-user:8081",
    )
    values.update(overrides)
    return Settings(**values)


def make_discovery(handler, clock=None, **overrides):
    client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    return NacosDiscovery(make_settings(**overrides), client=client, clock=clock or FakeClock())


def hosts(*pairs, healthy=True):
    return {"hosts": [{"ip": ip, "port": port, "healthy": healthy, "enabled": True, "weight": 1.0}
                      for ip, port in pairs]}


async def test_register_sends_v1_params_without_empty_namespace():
    seen = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        return httpx.Response(200, text="ok")

    discovery = make_discovery(handler, nacos_namespace="")
    assert await discovery.register() is True
    request = seen[0]
    assert request.method == "POST"
    assert request.url.path == "/nacos/v1/ns/instance"
    params = request.url.params
    assert params["serviceName"] == "zhiwei-ai"
    assert params["groupName"] == "DEFAULT_GROUP"
    assert params["ip"] == "10.0.0.9" and params["port"] == "8000"
    assert params["ephemeral"] == "true" and params["healthy"] == "true" and params["enabled"] == "true"
    assert "namespaceId" not in params
    # 在线 / 离线是企业维度的（每家企业自己接入模型），实例元数据里不再有 offline
    assert json.loads(params["metadata"]) == {"version": "1.0.0"}
    assert discovery.status == "registered"


async def test_namespace_is_sent_when_configured():
    seen = []

    def handler(request):
        seen.append(request)
        return httpx.Response(200, text="ok")

    discovery = make_discovery(handler, nacos_namespace="dev")
    await discovery.register()
    assert seen[0].url.params["namespaceId"] == "dev"


async def test_heartbeat_reregisters_on_20404():
    calls = []

    def handler(request):
        calls.append((request.method, request.url.path))
        if request.url.path.endswith("/beat"):
            beat = json.loads(request.url.params["beat"])
            assert beat["serviceName"] == "DEFAULT_GROUP@@zhiwei-ai"
            assert beat["ip"] == "10.0.0.9" and beat["port"] == 8000 and beat["scheduled"] is True
            return httpx.Response(200, json={"code": 20404})
        return httpx.Response(200, text="ok")

    discovery = make_discovery(handler)
    await discovery.register()
    await discovery.heartbeat()
    assert calls == [("POST", "/nacos/v1/ns/instance"),
                     ("PUT", "/nacos/v1/ns/instance/beat"),
                     ("POST", "/nacos/v1/ns/instance")]
    assert discovery.status == "registered"


async def test_heartbeat_network_error_marks_unavailable_without_raising():
    state = {"down": False}

    def handler(request):
        if state["down"]:
            raise httpx.ConnectError("refused")
        return httpx.Response(200, text="ok")

    discovery = make_discovery(handler)
    await discovery.register()
    state["down"] = True
    await discovery.heartbeat()
    assert discovery.status == "unavailable"
    assert await discovery.register() is False


async def test_stop_deregisters():
    calls = []

    def handler(request):
        calls.append(request.method)
        return httpx.Response(200, text="ok")

    discovery = make_discovery(handler)
    await discovery.register()
    await discovery.stop()
    assert calls == ["POST", "DELETE"]


async def test_resolve_round_robin_and_caches_for_ttl():
    clock = FakeClock()
    queries = []

    def handler(request):
        queries.append(request.url.params["serviceName"])
        assert request.url.params["healthyOnly"] == "true"
        return httpx.Response(200, json=hosts(("10.0.0.1", 8082), ("10.0.0.2", 8082)))

    discovery = make_discovery(handler, clock=clock)
    urls = [await discovery.resolve(KNOWLEDGE_SERVICE) for _ in range(4)]
    assert urls == ["http://10.0.0.1:8082", "http://10.0.0.2:8082"] * 2
    assert queries == [KNOWLEDGE_SERVICE]

    clock.now += CACHE_SECONDS + 1
    await discovery.resolve(KNOWLEDGE_SERVICE)
    assert queries == [KNOWLEDGE_SERVICE, KNOWLEDGE_SERVICE]


async def test_resolve_falls_back_to_static_when_nacos_unreachable():
    def handler(request):
        raise httpx.ConnectError("refused")

    discovery = make_discovery(handler)
    assert await discovery.resolve(KNOWLEDGE_SERVICE) == "http://static-knowledge:8082"
    assert await discovery.resolve(CHAT_SERVICE) == "http://static-chat:8083"
    assert await discovery.resolve(USER_SERVICE) == "http://static-user:8081"


async def test_resolve_falls_back_when_no_healthy_instance():
    def handler(request):
        return httpx.Response(200, json={"hosts": []})

    discovery = make_discovery(handler)
    assert await discovery.resolve(USER_SERVICE) == "http://static-user:8081"


async def test_resolve_keeps_stale_instances_when_nacos_goes_down():
    clock = FakeClock()
    state = {"down": False}

    def handler(request):
        if state["down"]:
            raise httpx.ConnectError("refused")
        return httpx.Response(200, json=hosts(("10.0.0.7", 8083)))

    discovery = make_discovery(handler, clock=clock)
    assert await discovery.resolve(CHAT_SERVICE) == "http://10.0.0.7:8083"
    state["down"] = True
    clock.now += CACHE_SECONDS + 1
    assert await discovery.resolve(CHAT_SERVICE) == "http://10.0.0.7:8083"


async def test_disabled_never_calls_nacos():
    def handler(request):
        raise AssertionError("should not call nacos")

    discovery = make_discovery(handler, nacos_enabled=False)
    assert discovery.status == "disabled"
    assert await discovery.resolve(KNOWLEDGE_SERVICE) == "http://static-knowledge:8082"
    await discovery.start()
    await discovery.stop()


async def test_java_client_uses_discovered_instance():
    def nacos(request):
        return httpx.Response(200, json=hosts(("10.0.0.3", 8081)))

    discovery = make_discovery(nacos)
    seen = []

    def java(request):
        seen.append(str(request.url))
        return httpx.Response(200, json={"code": 0, "data": {"monthlyLimit": 10}})

    client = JavaClient(make_settings(), discovery)
    client._client = httpx.AsyncClient(transport=httpx.MockTransport(java))
    assert await client.user_quota("42") == {"monthlyLimit": 10}
    assert seen == ["http://10.0.0.3:8081/internal/users/quota/42"]


@pytest.mark.parametrize("enabled", [True, False])
async def test_java_client_static_url_when_nacos_down_or_disabled(enabled):
    def nacos(request):
        raise httpx.ConnectError("refused")

    discovery = make_discovery(nacos, nacos_enabled=enabled)
    seen = []

    def java(request):
        seen.append(request.url.host)
        return httpx.Response(200, json={"code": 0, "data": []})

    client = JavaClient(make_settings(nacos_enabled=enabled), discovery)
    client._client = httpx.AsyncClient(transport=httpx.MockTransport(java))
    await client.list_knowledge_bases("1")
    assert seen == ["static-knowledge"]


async def test_auth_enabled_logs_in_once_and_sends_token():
    """配置了 Nacos 账号：先登录换令牌，之后每个请求带 accessToken，令牌有效期内不重复登录。"""
    seen = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        if request.url.path == "/nacos/v1/auth/login":
            return httpx.Response(200, json={"accessToken": "t1", "tokenTtl": 18000})
        return httpx.Response(200, text="ok")

    discovery = make_discovery(handler, nacos_username="nacos", nacos_password="secret")
    assert await discovery.register() is True
    await discovery.heartbeat()

    paths = [r.url.path for r in seen]
    assert paths == ["/nacos/v1/auth/login", "/nacos/v1/ns/instance", "/nacos/v1/ns/instance/beat"]
    assert b"username=nacos" in seen[0].content and b"password=secret" in seen[0].content
    assert seen[1].url.params["accessToken"] == "t1"
    assert seen[2].url.params["accessToken"] == "t1"


async def test_rejected_token_triggers_relogin_once():
    """令牌被 Nacos 拒绝（403，例如 Nacos 重启后旧令牌失效）：重新登录并用新令牌重试一次。"""
    tokens = iter(["old", "new"])
    seen = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request)
        if request.url.path == "/nacos/v1/auth/login":
            return httpx.Response(200, json={"accessToken": next(tokens), "tokenTtl": 18000})
        if request.url.params.get("accessToken") == "old":
            return httpx.Response(403, text="token invalid")
        return httpx.Response(200, text="ok")

    discovery = make_discovery(handler, nacos_username="nacos", nacos_password="secret")
    assert await discovery.register() is True
    registers = [r for r in seen if r.url.path == "/nacos/v1/ns/instance"]
    assert [r.url.params["accessToken"] for r in registers] == ["old", "new"]


async def test_login_failure_is_treated_as_nacos_unavailable():
    """账号密码错误：注册失败、状态 unavailable，后台循环继续重试，不抛出到调用方。"""
    def handler(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/nacos/v1/auth/login":
            return httpx.Response(403, text="unknown user!")
        return httpx.Response(200, text="ok")

    discovery = make_discovery(handler, nacos_username="nacos", nacos_password="wrong")
    assert await discovery.register() is False
    assert discovery.status == "unavailable"
