"""模型服务按企业解析（没有环境变量兜底）、API 密钥解密、企业配置缓存。"""
from __future__ import annotations

import asyncio
import base64

import httpx
import pytest

from app.core.config import Settings
from app.services.embedder import LOCAL_SPACE, EmbeddingService
from app.services.llm.openai_compat import OpenAICompatClient
from app.services.provider import ProviderResolver, SecretError, decrypt_secret, encrypt_secret
from app.services.runtime_config import AgentRuntimeConfig, TenantConfigStore, current_config, use_config

TOKEN = "internal-token-for-test"


def _settings(tmp_path, **kw):
    return Settings(_env_file=None, data_dir=tmp_path, internal_token=TOKEN, nacos_enabled=False, **kw)


def _tenant(tenant_id: str, **kw) -> AgentRuntimeConfig:
    return AgentRuntimeConfig(tenant_id=tenant_id, version=1, **kw)


class FakeAdmin:
    """运营服务：按企业返回配置，记录拉取次数；fail=True 时模拟服务不可用。"""

    def __init__(self, configs: dict[str, dict]):
        self.configs = configs
        self.calls: list[str] = []
        self.fail = False

    async def agent_config(self, tenant_id: str) -> dict:
        self.calls.append(tenant_id)
        await asyncio.sleep(0)
        if self.fail:
            raise RuntimeError("admin down")
        return self.configs[tenant_id]


def test_java_compatible_format_roundtrip():
    stored = encrypt_secret("sk-relay-abc", TOKEN)
    assert stored.startswith("v1:") and "sk-relay" not in stored
    assert decrypt_secret(stored, TOKEN) == "sk-relay-abc"
    # 12 字节 IV + 密文 + 16 字节 GCM 标签，与 Java Cipher("AES/GCM/NoPadding") 的输出布局一致
    assert len(base64.b64decode(stored[3:])) == 12 + len("sk-relay-abc") + 16
    with pytest.raises(SecretError):
        decrypt_secret(stored, "another-token")
    with pytest.raises(SecretError):
        decrypt_secret("sk-plain", TOKEN)


def test_without_tenant_config_everything_is_offline(tmp_path):
    """平台不提供模型：没有激活企业配置（或企业没接入）时一律离线，不会偷偷用部署环境里的密钥。"""
    resolver = ProviderResolver(_settings(tmp_path))
    use_config(AgentRuntimeConfig())
    provider = resolver.current()
    assert provider.offline and not provider.remote_embedding
    assert (provider.base_url, provider.api_key, provider.chat_model) == ("", "", "")


def test_tenant_values_are_used_and_each_missing_piece_means_offline(tmp_path):
    resolver = ProviderResolver(_settings(tmp_path))
    key = encrypt_secret("sk-relay", TOKEN)

    use_config(_tenant("2", llm_base_url="https://relay.example.com/v1/", llm_api_key=key,
                       model="deepseek-chat", embedding_model="bge-m3"))
    full = resolver.current()
    assert (full.base_url, full.api_key, full.chat_model, full.embedding_model) == (
        "https://relay.example.com/v1", "sk-relay", "deepseek-chat", "bge-m3")
    assert not full.offline and full.remote_embedding

    # 没填对话模型（占位值）：对话离线；向量模型填了照样走企业的向量接口
    use_config(_tenant("2", llm_base_url="https://relay.example.com/v1", llm_api_key=key,
                       model="offline-default", embedding_model="bge-m3"))
    assert resolver.current().offline and resolver.current().remote_embedding

    # 没填向量模型：对话在线，向量用内置本地向量
    use_config(_tenant("2", llm_base_url="https://relay.example.com/v1", llm_api_key=key, model="deepseek-chat"))
    assert not resolver.current().offline and not resolver.current().remote_embedding

    assert resolver.resolve("https://relay.example.com/v1", "", "deepseek-chat", "").offline


def test_undecryptable_key_keeps_tenant_offline(tmp_path):
    resolver = ProviderResolver(_settings(tmp_path))
    resolved = resolver.resolve("https://relay.example.com/v1", encrypt_secret("sk-old", "rotated-token"),
                                "deepseek-chat", "")
    assert resolved.api_key == "" and resolved.offline
    assert "无法解密" in resolved.key_error


async def test_store_caches_per_tenant_and_shares_concurrent_loads():
    admin = FakeAdmin({"2": {"version": 3, "model": "m-2"}, "3": {"version": 7, "model": "m-3"}})
    store = TenantConfigStore(admin, ttl_seconds=30)

    first, second, other = await asyncio.gather(store.get("2"), store.get("2"), store.get("3"))
    assert (first.version, second.version, other.version) == (3, 3, 7)
    # 同一企业的并发未命中只拉一次
    assert sorted(admin.calls) == ["2", "3"]

    await store.get("2")
    assert admin.calls.count("2") == 1

    # 保存后运营服务通知失效：下一次重新拉取，拿到新版本
    admin.configs["2"] = {"version": 4, "model": "m-2b"}
    assert store.invalidate("2") is True
    assert (await store.get("2")).version == 4
    assert admin.calls.count("2") == 2


async def test_store_expires_and_keeps_last_known_config_when_admin_is_down():
    now = [0.0]
    admin = FakeAdmin({"2": {"version": 3, "llmBaseUrl": "https://relay.example.com/v1"}})
    store = TenantConfigStore(admin, ttl_seconds=30, clock=lambda: now[0])
    assert (await store.get("2")).version == 3

    now[0] = 31
    admin.fail = True
    stale = await store.get("2")
    assert stale.version == 3 and stale.llm_base_url == "https://relay.example.com/v1"

    # 从来没拿到过的企业：内置默认值（离线），问答照样可用
    unknown = await store.get("9")
    assert unknown.version == 0 and unknown.tenant_id == "9" and unknown.llm_base_url == ""


async def test_activate_isolates_concurrent_tenants(tmp_path):
    """两家企业的请求并发：每个任务只看到自己企业的模型服务。"""
    key = encrypt_secret("sk-a", TOKEN)
    admin = FakeAdmin({"A": {"version": 1, "llmBaseUrl": "https://a.example.com/v1", "llmApiKey": key,
                             "model": "model-a"},
                       "B": {"version": 1}})
    store = TenantConfigStore(admin)
    resolver = ProviderResolver(_settings(tmp_path))

    async def serve(tenant: str):
        await store.activate(tenant)
        await asyncio.sleep(0)
        return current_config().tenant_id, resolver.current()

    (ta, pa), (tb, pb) = await asyncio.gather(serve("A"), serve("B"))
    assert (ta, pa.chat_model, pa.offline) == ("A", "model-a", False)
    assert (tb, pb.offline) == ("B", True)


async def test_clients_call_the_tenant_relay(tmp_path, monkeypatch):
    """企业接入中转站后，对话和向量都发往企业填写的地址、带企业的密钥。"""
    settings = _settings(tmp_path)
    resolver = ProviderResolver(settings)
    seen: list[tuple[str, str]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append((str(request.url), request.headers["authorization"]))
        if request.url.path.endswith("/embeddings"):
            return httpx.Response(200, json={"data": [{"index": 0, "embedding": [0.6, 0.8]}]})
        return httpx.Response(200, json={"model": "relay-model", "choices": [{"message": {"content": "成功"}}]})

    real = httpx.AsyncClient
    monkeypatch.setattr(httpx, "AsyncClient", lambda **kw: real(transport=httpx.MockTransport(handler), **kw))

    use_config(_tenant("2", llm_base_url="https://relay.example.com/v1", llm_api_key=encrypt_secret("sk-relay", TOKEN),
                       model="relay-model", embedding_model="relay-embed"))
    llm = OpenAICompatClient(settings, resolver)
    result = await llm.chat([{"role": "user", "content": "hi"}], resolver.current().chat_model, 0, 1)
    vectors, space = await EmbeddingService(settings, resolver).embed_with_space(["你好"])

    assert result.content == "成功"
    assert seen[0] == ("https://relay.example.com/v1/chat/completions", "Bearer sk-relay")
    assert seen[1] == ("https://relay.example.com/v1/embeddings", "Bearer sk-relay")
    assert space == "remote:relay-embed" and vectors.shape == (1, 2)

    # 同一企业没填向量模型：不调用向量接口，用本地向量
    use_config(_tenant("2", llm_base_url="https://relay.example.com/v1", llm_api_key=encrypt_secret("sk-relay", TOKEN),
                       model="relay-model"))
    _, local_space = await EmbeddingService(settings, resolver).embed_with_space(["你好"])
    assert local_space == LOCAL_SPACE and len(seen) == 2
