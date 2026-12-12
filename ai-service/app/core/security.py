"""服务间鉴权。

本服务只接受 Java 的内部调用，鉴权方式是共享令牌；用户身份与权限已在 Java 侧完成校验。
"""
from __future__ import annotations

import hmac

from fastapi import Header, HTTPException, status

from app.core.config import settings


async def require_internal_token(
    x_internal_token: str | None = Header(default=None, alias="X-Internal-Token"),
) -> None:
    """校验服务间共享令牌。

    本服务不暴露给浏览器：所有 /v1 接口只允许 Java 服务调用，
    和 Java 侧的 InternalAuthFilter 采用同一套约定。
    使用 compare_digest 做常量时间比较，避免时序侧信道。

    Raises:
        HTTPException: 令牌缺失或不匹配时返回 401。
    """
    provided = x_internal_token or ""
    # 普通 == 在第一个不同字符处就返回，耗时会泄露匹配到第几位；compare_digest 耗时与内容无关
    if not hmac.compare_digest(provided, settings.internal_token):
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="invalid internal token")
