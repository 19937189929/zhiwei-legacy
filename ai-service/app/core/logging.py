"""日志配置与 requestId 透传。

requestId 存在 contextvar 中：每个 HTTP 请求、每条 MQ 消息各自设置，异步任务之间互不串号。
日志格式里的 ``req=`` 字段与 Java 侧 MDC 中的 requestId 是同一个值，便于跨服务检索。
"""
from __future__ import annotations

import contextvars
import logging
import sys

# 用 contextvar 而不是 threading.local：同一线程上的多个协程需要各自独立的值
_request_id: contextvars.ContextVar[str] = contextvars.ContextVar("request_id", default="-")


def set_request_id(value: str | None) -> None:
    """设置当前上下文的 requestId；为空时记为 ``-``。"""
    _request_id.set(value or "-")


def current_request_id() -> str:
    """读取当前上下文的 requestId，供回调 Java 时放进 ``X-Request-Id``。"""
    return _request_id.get()


class _RequestIdFilter(logging.Filter):
    """把 requestId 注入到每条 LogRecord，供格式串中的 ``%(request_id)s`` 使用。"""

    def filter(self, record: logging.LogRecord) -> bool:
        record.request_id = _request_id.get()
        return True


def setup_logging(level: str = "INFO") -> None:
    """配置根 logger：输出到 stdout，带 requestId。

    会清空根 logger 已有的 handler，重复调用不会重复输出。
    """
    handler = logging.StreamHandler(sys.stdout)
    handler.setFormatter(logging.Formatter(
        "%(asctime)s %(levelname)-5s [%(name)s] req=%(request_id)s - %(message)s",
        datefmt="%Y-%m-%d %H:%M:%S",
    ))
    # filter 挂在 handler 上而不是 logger 上：三方库的 logger 也会经过这个 handler，
    # 挂在 logger 上则只对根 logger 直接发出的记录生效，其余记录会因缺字段而格式化失败
    handler.addFilter(_RequestIdFilter())

    root = logging.getLogger()
    root.handlers.clear()
    root.addHandler(handler)
    root.setLevel(level.upper())

    # 三方库默认嗓门太大，按需压低
    logging.getLogger("httpx").setLevel(logging.WARNING)
    logging.getLogger("aio_pika").setLevel(logging.WARNING)
    logging.getLogger("jieba").setLevel(logging.WARNING)
