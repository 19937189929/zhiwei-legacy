"""当前请求代表的用户与租户。

Java 对话服务调用 ``/v1/agent/stream`` 时带上已鉴权的用户与租户；Agent 在回答过程中调用 Java 内部接口
（查知识库、检索文档、查用量……）时，必须把同一个身份带回去：Java 侧的租户拦截器据 ``X-Tenant-Id``
给 SQL 追加租户条件，知识服务据用户的授权快照判断哪些共享知识库可读。

用 ``contextvars`` 而不是给每个工具函数加参数：同一个 ``JavaClient`` 实例被并发的多个问答共享，
contextvar 在每个 asyncio 任务里互相隔离，不会串号；新建的子任务会继承创建时的值。
"""
from __future__ import annotations

import contextvars

_tenant_id: contextvars.ContextVar[str | None] = contextvars.ContextVar("tenant_id", default=None)
_user_id: contextvars.ContextVar[str | None] = contextvars.ContextVar("user_id", default=None)


def set_identity(user_id: str | None, tenant_id: str | None) -> None:
    """在问答请求开始时调用，之后同一任务内的 Java 回调都会带上这两个头。"""
    _user_id.set(user_id or None)
    _tenant_id.set(tenant_id or None)


def current_tenant_id() -> str | None:
    return _tenant_id.get()


def current_user_id() -> str | None:
    return _user_id.get()


def identity_headers() -> dict[str, str]:
    """回调 Java 内部接口时附加的身份头；没有身份（如解析任务的回调）时返回空字典。"""
    headers: dict[str, str] = {}
    if _tenant_id.get():
        headers["X-Tenant-Id"] = _tenant_id.get()
    if _user_id.get():
        headers["X-User-Id"] = _user_id.get()
    return headers
