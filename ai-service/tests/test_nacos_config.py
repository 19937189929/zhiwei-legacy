"""Nacos 配置中心：zhiwei-ai.yaml 的读取、优先级、失败兜底。"""
import httpx
import pytest

from app.core import config as config_module
from app.core.config import Settings


class FakeNacos:
    """替换 config 模块里的 httpx.get，记录请求并返回预设响应。"""

    def __init__(self, status=200, text="", error=None):
        self.status, self.text, self.error = status, text, error
        self.calls = []

    def __call__(self, url, params=None, timeout=None):
        self.calls.append((url, dict(params or {})))
        if self.error:
            raise self.error
        return httpx.Response(self.status, text=self.text)


@pytest.fixture()
def nacos(monkeypatch):
    def install(**kwargs):
        fake = FakeNacos(**kwargs)
        monkeypatch.setattr(config_module.httpx, "get", fake)
        return fake

    # 不受本机环境变量影响：别的测试可能把 ai-service/.env 加载进了进程环境（RETRIEVAL_TOP_K=6 之类）
    for name in Settings.model_fields:
        monkeypatch.delenv(name.upper(), raising=False)
    return install


def test_disabled_by_default_does_not_call_nacos(nacos):
    fake = nacos(text="chunk_size: 500")
    settings = Settings(_env_file=None)
    assert fake.calls == []
    assert settings.chunk_size == 700
    assert config_module.NACOS_CONFIG_STATUS == "disabled"


def test_values_from_nacos_apply_and_namespace_is_sent(nacos):
    fake = nacos(text="chunk_size: 500\nrerank_enabled: false\nretrieval_top_k: 8\n")
    settings = Settings(_env_file=None, nacos_config_enabled=True, nacos_namespace="zhiwei-test",
                        nacos_server_addr="nacos:8848")
    assert (settings.chunk_size, settings.rerank_enabled, settings.retrieval_top_k) == (500, False, 8)
    url, params = fake.calls[0]
    assert url == "http://nacos:8848/nacos/v1/cs/configs"
    assert params == {"dataId": "zhiwei-ai.yaml", "group": "DEFAULT_GROUP", "tenant": "zhiwei-test"}
    assert config_module.NACOS_CONFIG_STATUS == "loaded:zhiwei-test/zhiwei-ai.yaml:3"


def test_environment_variable_wins_over_nacos(nacos, monkeypatch):
    nacos(text="chunk_size: 500\nretrieval_top_k: 8\n")
    monkeypatch.setenv("NACOS_CONFIG_ENABLED", "true")
    monkeypatch.setenv("CHUNK_SIZE", "900")
    settings = Settings(_env_file=None)
    assert settings.chunk_size == 900          # 环境变量优先
    assert settings.retrieval_top_k == 8       # 没设环境变量的仍取 Nacos


def test_secrets_and_unknown_keys_are_ignored(nacos):
    nacos(text="internal_token: leaked\nrabbitmq_url: amqp://x\nnacos_namespace: other\nno_such_key: 1\nchunk_size: 600\n")
    settings = Settings(_env_file=None, nacos_config_enabled=True)
    assert settings.internal_token == "zhiwei-internal-dev-token"
    assert settings.rabbitmq_url.startswith("amqp://zhiwei")
    assert settings.nacos_namespace == "zhiwei-dev"
    assert settings.chunk_size == 600
    assert config_module.NACOS_CONFIG_STATUS.endswith(":1")


@pytest.mark.parametrize("kwargs, status", [
    ({"status": 404}, "missing:zhiwei-dev/zhiwei-ai.yaml"),
    ({"error": httpx.ConnectError("refused")}, "failed:zhiwei-dev/zhiwei-ai.yaml"),
    ({"text": "- not\n- a mapping\n"}, "failed:zhiwei-dev/zhiwei-ai.yaml"),
])
def test_failures_fall_back_to_defaults(nacos, kwargs, status):
    nacos(**kwargs)
    settings = Settings(_env_file=None, nacos_config_enabled=True)
    assert settings.chunk_size == 700
    assert config_module.NACOS_CONFIG_STATUS == status


def test_auth_enabled_sends_access_token(nacos, monkeypatch):
    fake = nacos(text="chunk_size: 500\n")
    logins = []

    def fake_post(url, data=None, timeout=None):
        logins.append((url, dict(data or {})))
        return httpx.Response(200, json={"accessToken": "cfg-token", "tokenTtl": 18000})

    monkeypatch.setattr(httpx, "post", fake_post)
    settings = Settings(_env_file=None, nacos_config_enabled=True, nacos_server_addr="nacos:8848",
                        nacos_username="nacos", nacos_password="secret")
    assert settings.chunk_size == 500
    assert logins == [("http://nacos:8848/nacos/v1/auth/login", {"username": "nacos", "password": "secret"})]
    assert fake.calls[0][1]["accessToken"] == "cfg-token"


def test_login_failure_falls_back_to_defaults(nacos, monkeypatch):
    nacos(text="chunk_size: 500\n")
    monkeypatch.setattr(httpx, "post", lambda url, data=None, timeout=None: httpx.Response(403, text="denied"))
    settings = Settings(_env_file=None, nacos_config_enabled=True, nacos_username="nacos", nacos_password="wrong")
    assert settings.chunk_size == 700
    assert config_module.NACOS_CONFIG_STATUS == "failed:zhiwei-dev/zhiwei-ai.yaml"
