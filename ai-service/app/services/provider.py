"""模型服务的实际取值：当前企业在控制台「Agent 配置」里接入的 OpenAI 兼容接口。

链路位置：企业管理员保存 -> Java 写 ``agent_config``（API 密钥只存密文）-> ``TenantConfigStore`` 按企业拉取、
放进当前任务的上下文 -> 本模块在每次调用模型接口前解析出地址、密钥、模型名。

平台本身不提供大模型，也没有"部署环境里的默认模型"：企业没有接入（地址、密钥、对话模型任一为空）就是离线模式，
回答走抽取式；没有填向量模型就用内置本地向量。

API 密钥在传输、缓存里都是密文，只在这里解密到内存。加密规则与 Java ``SecretCipher`` 一致：
AES-256-GCM，``v1:Base64(12 字节 IV || 密文 || 16 字节标签)``，AES 密钥 = SHA-256("zhiwei-ai-provider:" + INTERNAL_TOKEN)。
"""
from __future__ import annotations

import base64
import hashlib
import logging
import os
from dataclasses import dataclass
from functools import lru_cache

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

logger = logging.getLogger(__name__)

_PREFIX = "v1:"
_DERIVE_LABEL = "zhiwei-ai-provider:"
_IV_BYTES = 12
#: 模型名占位值：企业还没有填写对话模型（离线模式）。与 Java ``AgentConfigService.MODEL_PLACEHOLDER`` 一致。
MODEL_PLACEHOLDER = "offline-default"


class SecretError(ValueError):
    """密文格式不对、被篡改，或 INTERNAL_TOKEN 已更换导致无法解密。"""


def _key(secret: str) -> bytes:
    return hashlib.sha256((_DERIVE_LABEL + secret).encode("utf-8")).digest()


def encrypt_secret(plain: str, secret: str) -> str:
    """加密（只在测试与连通性测试里用到，正式密文都由 Java 生成）。"""
    iv = os.urandom(_IV_BYTES)
    body = AESGCM(_key(secret)).encrypt(iv, plain.encode("utf-8"), None)
    return _PREFIX + base64.b64encode(iv + body).decode("ascii")


@lru_cache(maxsize=32)
def decrypt_secret(stored: str, secret: str) -> str:
    """解密。结果按 (密文, 密钥) 缓存：每次问答都要用，AES-GCM 虽然便宜也没必要重复算。

    Raises:
        SecretError: 无法解密。
    """
    if not stored.startswith(_PREFIX):
        raise SecretError("unsupported secret format")
    try:
        raw = base64.b64decode(stored[len(_PREFIX):], validate=True)
        if len(raw) <= _IV_BYTES:
            raise SecretError("secret too short")
        return AESGCM(_key(secret)).decrypt(raw[:_IV_BYTES], raw[_IV_BYTES:], None).decode("utf-8")
    except (InvalidTag, ValueError) as exc:
        raise SecretError("decrypt failed") from exc


#: 对话接口协议：OpenAI Chat Completions（兼容面最广）或 Responses（OpenAI 新接口，Codex 走的就是它）
WIRE_CHAT = "chat"
WIRE_RESPONSES = "responses"
WIRE_APIS = (WIRE_CHAT, WIRE_RESPONSES)


@dataclass(frozen=True)
class ProviderConfig:
    """一次调用实际使用的模型服务。

    对话和向量是两个独立的服务：向量可以和对话用同一个中转站，也可以单独接到别处（例如对话走中转站、
    向量走阿里云百炼或本机 Ollama）——很多中转站根本不提供向量接口。

    Attributes:
        base_url: 对话接口地址（含 /v1），末尾不带斜杠；未接入时为空。
        api_key: 对话接口密钥明文，只在内存里；未接入或解不开时为空。
        chat_model: 对话模型；未填写时为空。
        embedding_model: 向量模型；为空表示使用内置本地向量。
        key_error: 保存了密钥却解不开时的说明（此时为离线模式），否则为空。
        wire_api: 对话接口协议，``chat`` 或 ``responses``。
        embedding_base_url: 向量接口地址；企业没有单独填写时等于对话接口地址。
        embedding_api_key: 向量接口密钥明文；单独填写了向量地址时只用单独的密钥（可以为空，如本机 Ollama），
            不会把对话接口的密钥发给另一家服务。
        embedding_key_error: 向量密钥解不开时的说明。
    """

    base_url: str
    api_key: str
    chat_model: str
    embedding_model: str
    key_error: str = ""
    wire_api: str = WIRE_CHAT
    embedding_base_url: str = ""
    embedding_api_key: str = ""
    embedding_key_error: str = ""

    @property
    def offline(self) -> bool:
        """地址、密钥、对话模型任一为空即为离线模式：不调用外部模型，回答走抽取式。"""
        return not self.base_url or not self.api_key or not self.chat_model

    @property
    def remote_embedding(self) -> bool:
        """是否调用企业的向量接口：向量地址和向量模型都已填写（密钥可以为空）。否则用内置本地向量。"""
        return bool(self.embedding_base_url and self.embedding_model) and not self.embedding_key_error


class ProviderResolver:
    """把企业配置（可能有空项、密钥是密文）解析成实际取值。"""

    def __init__(self, settings):
        self._settings = settings
        self._warned: set[str] = set()

    def current(self) -> ProviderConfig:
        """当前任务所服务企业的模型服务，每次调用模型接口前取一次。"""
        # 延迟导入：runtime_config -> prompts -> retrieval -> embedder -> provider 会形成循环导入
        from app.services.runtime_config import current_config

        config = current_config()
        return self.resolve(config.llm_base_url, config.llm_api_key, config.model, config.embedding_model,
                            wire_api=config.llm_wire_api, embedding_base_url=config.embedding_base_url,
                            embedding_api_key_cipher=config.embedding_api_key)

    def resolve(self, base_url: str, api_key_cipher: str, model: str, embedding_model: str, *,
                wire_api: str = WIRE_CHAT, embedding_base_url: str = "",
                embedding_api_key_cipher: str = "") -> ProviderConfig:
        """解析企业的取值。连通性测试用页面上未保存的值调用它。

        向量地址为空表示"和对话用同一个服务"，沿用对话的地址和密钥。
        """
        base_url = (base_url or "").strip().rstrip("/")
        key, key_error = self._decrypt(api_key_cipher, "API 密钥", "当前为离线模式")
        own_embedding = (embedding_base_url or "").strip().rstrip("/")
        if own_embedding:
            embedding_key, embedding_error = self._decrypt(embedding_api_key_cipher, "向量接口密钥",
                                                           "向量改用内置离线向量")
        else:
            # 和对话同一个服务：对话密钥没有（或解不开）时向量接口也调不通，直接用本地向量，不白跑一次 401
            own_embedding, embedding_key, embedding_error = (base_url if key else ""), key, ""
        return ProviderConfig(
            base_url=base_url,
            api_key=key,
            chat_model="" if not model or model == MODEL_PLACEHOLDER else model.strip(),
            embedding_model=(embedding_model or "").strip(),
            key_error=key_error,
            wire_api=wire_api if wire_api in WIRE_APIS else WIRE_CHAT,
            embedding_base_url=own_embedding,
            embedding_api_key=embedding_key,
            embedding_key_error=embedding_error,
        )

    def _decrypt(self, cipher: str, label: str, consequence: str) -> tuple[str, str]:
        """解密一个密文，返回 (明文, 错误说明)；没有密文时两者都是空串。"""
        if not cipher:
            return "", ""
        try:
            return decrypt_secret(cipher, self._settings.internal_token), ""
        except SecretError:
            if cipher not in self._warned:
                self._warned.add(cipher)
                logger.warning("tenant %s cannot be decrypted", label)
            return "", f"保存的{label}无法解密（INTERNAL_TOKEN 可能已更换），{consequence}，请在 Agent 配置里重新填写"
