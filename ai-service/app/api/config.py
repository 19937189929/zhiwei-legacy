"""Agent 配置接口。

链路位置：企业管理员在控制台保存 Agent 配置 -> Java 运营服务写入 MySQL ``agent_config``（每家企业一套版本）
-> POST ``/v1/config/invalidate`` 通知本服务丢弃该企业的缓存，下一次请求重新拉取（见 ``TenantConfigStore``）。
控制台"测试连接" -> Java -> POST ``/v1/config/test``：用页面上未保存的模型服务真的调一次接口。
"""
from __future__ import annotations

import asyncio
import time

import httpx
from fastapi import APIRouter, Depends, Query

from app.container import container
from app.core.security import require_internal_token
from app.schemas.chat import ConfigInvalidatePayload, ProviderTestPayload
from app.services.llm.openai_compat import LLMError
from app.services.provider import WIRE_APIS, WIRE_CHAT, WIRE_RESPONSES

router = APIRouter(prefix="/v1", tags=["config"], dependencies=[Depends(require_internal_token)])

#: 测试对话时让模型回的话：足够短，任何模型都能答，max_tokens 很小也不会被截断成空。
_PING = [{"role": "user", "content": "请只回复两个字：成功"}]
#: 连通性测试每项的超时（秒）：两种协议和向量接口并行测，Java 侧整体等 60 秒
_TEST_TIMEOUT = 30.0


@router.get("/config")
async def get_config(tenant_id: str = Query(alias="tenantId", min_length=1, max_length=32)) -> dict:
    """排查用：本实例缓存的某家企业的配置（没有缓存时 ``cached`` 为 false，不会触发拉取）。

    模型服务只返回"实际生效的地址、模型、是否在线"，API 密钥（无论密文还是明文）都不返回。
    """
    config = container.runtime.cached(tenant_id)
    if config is None:
        return {"instance": container.settings.instance_address, "tenantId": tenant_id, "cached": False}
    provider = container.provider.resolve(config.llm_base_url, config.llm_api_key, config.model,
                                          config.embedding_model, wire_api=config.llm_wire_api,
                                          embedding_base_url=config.embedding_base_url,
                                          embedding_api_key_cipher=config.embedding_api_key)
    return {
        "instance": container.settings.instance_address,
        "tenantId": tenant_id,
        "cached": True,
        "version": config.version,
        "model": config.model,
        "topK": config.top_k,
        "enabledTools": list(config.enabled_tools),
        "provider": {
            "mode": "offline" if provider.offline else "online",
            "baseUrl": provider.base_url,
            "chatModel": provider.chat_model,
            "wireApi": provider.wire_api,
            "embeddingModel": provider.embedding_model if provider.remote_embedding else "local-hash",
            "embeddingBaseUrl": provider.embedding_base_url,
            "keyError": provider.key_error or provider.embedding_key_error,
        },
    }


@router.post("/config/invalidate")
async def invalidate_config(payload: ConfigInvalidatePayload) -> dict:
    """企业保存了新配置：丢弃本实例的缓存，该企业的下一次请求重新拉取，立即生效。"""
    dropped = container.runtime.invalidate(payload.tenant_id)
    return {"ok": True, "dropped": dropped, "instance": container.settings.instance_address}


@router.post("/config/test")
async def test_provider(payload: ProviderTestPayload) -> dict:
    """用给定的模型服务（解析规则与正式生效时相同）调一次对话接口和向量接口。

    对话两种协议（Chat Completions、Responses）和向量接口并行测，每项最多 ``_TEST_TIMEOUT`` 秒：
    同一个中转站两种协议的速度可能差十倍以上，测出来给管理员选。
    和正式问答走同一套客户端代码，测通了就说明保存后能用。不修改任何配置。
    错误信息里带上服务端返回的状态码和正文片段（中转站的报错通常写在正文里），但绝不包含 API 密钥。
    """
    provider = _resolve(payload)
    result: dict = {
        "baseUrl": provider.base_url,
        "chatModel": provider.chat_model,
        "wireApi": provider.wire_api,
        "embeddingModel": provider.embedding_model,
        "embeddingBaseUrl": provider.embedding_base_url,
        "keyError": provider.key_error,
        "offline": provider.offline,
    }
    if not provider.base_url or not provider.api_key:
        reason = "未填写接口地址" if not provider.base_url else (provider.key_error or "未填写 API 密钥")
        result["chat"] = {"ok": False, "error": f"{reason}，当前为离线模式（抽取式回答）"}
    elif not provider.chat_model:
        result["chat"] = {"ok": False, "error": "未填写对话模型名，当前为离线模式（抽取式回答）"}

    tasks = {}
    if "chat" not in result:
        tasks["chat"] = _test_chat(provider, WIRE_CHAT)
        tasks["responses"] = _test_chat(provider, WIRE_RESPONSES)
    if provider.remote_embedding:
        tasks["embedding"] = _test_embedding(provider)
    outcomes = dict(zip(tasks, await asyncio.gather(*tasks.values())))

    if "chat" not in result:
        protocols = {name: outcomes[name] for name in WIRE_APIS}
        result["protocols"] = protocols
        result["chat"] = protocols[provider.wire_api]
        passed = [name for name in WIRE_APIS if protocols[name].get("ok")]
        if passed:
            result["recommendedWireApi"] = min(passed, key=lambda name: protocols[name]["latencyMs"])
    if "embedding" in outcomes:
        result["embedding"] = outcomes["embedding"]
    elif not provider.embedding_model:
        result["embedding"] = {"ok": True, "skipped": True, "dim": 0,
                               "error": "未填写向量模型，使用内置离线向量（检索主要依赖关键词）"}
    else:
        reason = provider.embedding_key_error or "未填写向量接口地址（或沿用的对话服务没有可用的密钥）"
        result["embedding"] = {"ok": False, "skipped": True, "error": f"{reason}，向量使用内置离线向量"}
    return result


def _resolve(payload: ProviderTestPayload):
    return container.provider.resolve(
        payload.llm_base_url, payload.llm_api_key, payload.model, payload.embedding_model,
        wire_api=payload.llm_wire_api, embedding_base_url=payload.embedding_base_url,
        embedding_api_key_cipher=payload.embedding_api_key)


async def _test_chat(provider, wire_api: str) -> dict:
    started = time.perf_counter()
    try:
        reply = await container.llm.chat(_PING, provider.chat_model, temperature=0, top_p=1, max_tokens=16,
                                         provider=provider, timeout=_TEST_TIMEOUT, wire_api=wire_api)
        return {"ok": True, "model": reply.model or provider.chat_model,
                "reply": reply.content.strip()[:40], "latencyMs": _ms(started)}
    except LLMError as exc:
        return {"ok": False, "error": _describe(exc, provider.api_key), "latencyMs": _ms(started)}


async def _test_embedding(provider) -> dict:
    started = time.perf_counter()
    try:
        vectors = await container.embedder.remote_embed(["连通性测试"], provider, timeout=_TEST_TIMEOUT)
        dim = 0 if vectors is None else int(vectors.shape[1])
        return {"ok": dim > 0, "model": provider.embedding_model, "dim": dim, "latencyMs": _ms(started),
                **({} if dim else {"error": "接口没有返回向量"})}
    except Exception as exc:  # noqa: BLE001 - 任何失败都转成页面可读的说明
        return {
            "ok": False, "model": provider.embedding_model, "latencyMs": _ms(started),
            "error": _describe(exc, provider.embedding_api_key)
                     + "（向量接口不可用时会自动改用内置离线向量，问答仍可用）",
        }


def _ms(started: float) -> int:
    return int((time.perf_counter() - started) * 1000)


def _describe(exc: Exception, api_key: str) -> str:
    """把异常整理成一句话：HTTP 错误带状态码和响应正文片段；任何情况下都把密钥从文本里抹掉。"""
    cause = exc.__cause__ if isinstance(exc, LLMError) and exc.__cause__ else exc
    if isinstance(cause, httpx.HTTPStatusError):
        body = cause.response.text.strip().replace("\n", " ")[:200]
        text = f"HTTP {cause.response.status_code}：{body or cause.response.reason_phrase}"
    elif isinstance(cause, httpx.TimeoutException):
        text = f"{int(_TEST_TIMEOUT)} 秒内没有返回：接口太慢或不可达（同一个中转站换另一种接口协议可能快得多）"
    elif isinstance(cause, httpx.ConnectError):
        text = f"无法连接：{cause}"
    else:
        text = str(cause) or cause.__class__.__name__
    if api_key:
        text = text.replace(api_key, "***")
    return text[:300]
