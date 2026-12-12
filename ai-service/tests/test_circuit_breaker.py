"""熔断器状态机，以及 JavaClient 按服务熔断的行为。"""
import asyncio

import httpx
import pytest

from app.core.config import Settings
from app.services.discovery import CHAT_SERVICE, KNOWLEDGE_SERVICE, USER_SERVICE
from app.services.java_client import CircuitBreaker, JavaClient, JavaServiceError


class FakeClock:
    def __init__(self):
        self.now = 0.0

    def __call__(self):
        return self.now


def test_state_machine_closed_open_half_open_closed():
    clock = FakeClock()
    breaker = CircuitBreaker("svc", failure_threshold=5, recovery_seconds=30, clock=clock)

    for _ in range(4):
        breaker.before_call()
        breaker.on_failure()
    assert breaker.state == CircuitBreaker.CLOSED

    breaker.before_call()
    breaker.on_failure()
    assert breaker.state == CircuitBreaker.OPEN
    with pytest.raises(JavaServiceError, match="熔断中"):
        breaker.before_call()

    clock.now = 29.9
    with pytest.raises(JavaServiceError):
        breaker.before_call()

    clock.now = 30.0
    assert breaker.state == CircuitBreaker.HALF_OPEN
    breaker.before_call()                       # 探测请求放行
    with pytest.raises(JavaServiceError, match="探测"):
        breaker.before_call()                   # 探测进行中，其他请求拒绝
    breaker.on_success()
    assert breaker.state == CircuitBreaker.CLOSED
    breaker.before_call()


def test_half_open_probe_failure_reopens_and_restarts_timer():
    clock = FakeClock()
    breaker = CircuitBreaker("svc", failure_threshold=1, recovery_seconds=30, clock=clock)
    breaker.before_call()
    breaker.on_failure()
    clock.now = 31
    breaker.before_call()
    breaker.on_failure()
    assert breaker.state == CircuitBreaker.OPEN
    clock.now = 50
    with pytest.raises(JavaServiceError):
        breaker.before_call()
    clock.now = 61
    breaker.before_call()


def test_success_resets_consecutive_count():
    breaker = CircuitBreaker("svc", failure_threshold=3, clock=FakeClock())
    for outcome in ["f", "f", "s", "f", "f"]:
        breaker.before_call()
        breaker.on_failure() if outcome == "f" else breaker.on_success()
    assert breaker.state == CircuitBreaker.CLOSED


def _client(handler, clock):
    settings = Settings(_env_file=None, nacos_enabled=False,
                        java_knowledge_url="http://k.test", java_chat_url="http://c.test",
                        java_user_url="http://u.test")
    client = JavaClient(settings, clock=clock)
    client._client = httpx.AsyncClient(transport=httpx.MockTransport(handler))
    return client


async def test_java_client_opens_per_service_and_recovers():
    clock = FakeClock()
    calls = {"count": 0}
    state = {"down": True}

    def handler(request):
        calls["count"] += 1
        if request.url.host == "c.test" and state["down"]:
            raise httpx.ConnectError("refused")
        return httpx.Response(200, json={"code": 0, "data": {}})

    client = _client(handler, clock)
    for _ in range(5):
        with pytest.raises(JavaServiceError, match="不可达"):
            await client.user_usage("1")
    assert client.breaker(CHAT_SERVICE).state == CircuitBreaker.OPEN

    before = calls["count"]
    with pytest.raises(JavaServiceError, match="熔断中"):
        await client.user_usage("1")
    assert calls["count"] == before             # 熔断期间不发请求

    # 其他服务不受影响
    assert await client.user_quota("1") == {}
    assert client.breaker(USER_SERVICE).state == CircuitBreaker.CLOSED

    state["down"] = False
    clock.now += 30
    assert await client.user_usage("1") == {}
    assert client.breaker(CHAT_SERVICE).state == CircuitBreaker.CLOSED


async def test_5xx_counts_but_4xx_and_business_errors_do_not():
    clock = FakeClock()
    responses = {"status": 404}

    def handler(request):
        if responses["status"] == 200:
            return httpx.Response(200, json={"code": 40400, "message": "不存在"})
        return httpx.Response(responses["status"], text="err")

    client = _client(handler, clock)
    for _ in range(6):
        with pytest.raises(JavaServiceError):
            await client.list_knowledge_bases("1")
    assert client.breaker(KNOWLEDGE_SERVICE).state == CircuitBreaker.CLOSED

    responses["status"] = 200
    for _ in range(6):
        with pytest.raises(JavaServiceError, match="不存在"):
            await client.list_knowledge_bases("1")
    assert client.breaker(KNOWLEDGE_SERVICE).state == CircuitBreaker.CLOSED

    responses["status"] = 503
    for _ in range(5):
        with pytest.raises(JavaServiceError, match="503"):
            await client.list_knowledge_bases("1")
    assert client.breaker(KNOWLEDGE_SERVICE).state == CircuitBreaker.OPEN


async def test_cancelled_probe_does_not_leave_breaker_stuck():
    """工具超时取消了半开探测请求：计为失败重新熔断，冷却后仍能再次探测。"""
    clock = FakeClock()
    gate = asyncio.Event()

    async def slow_handler(request):
        await gate.wait()
        return httpx.Response(200, json={"code": 0, "data": {}})

    settings = Settings(_env_file=None, nacos_enabled=False)
    client = JavaClient(settings, clock=clock)
    client._client = httpx.AsyncClient(transport=httpx.MockTransport(slow_handler))
    breaker = client.breaker(USER_SERVICE)
    for _ in range(5):
        breaker.before_call()
        breaker.on_failure()
    clock.now += 30

    with pytest.raises(asyncio.TimeoutError):
        await asyncio.wait_for(client.user_quota("1"), timeout=0.01)
    assert breaker.state == CircuitBreaker.OPEN
    clock.now += 30
    gate.set()
    assert await client.user_quota("1") == {}
    assert breaker.state == CircuitBreaker.CLOSED
