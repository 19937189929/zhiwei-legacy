"""测试公共夹具。"""
from __future__ import annotations

import pytest

from app.services.runtime_config import _current


@pytest.fixture(autouse=True)
def _reset_tenant_config():
    """每个测试结束后清掉激活的企业配置：同步测试里 ``use_config`` 设置的值会留在主线程上下文里，
    不清掉的话后面的测试会带着上一家企业的模型服务运行。"""
    token = _current.set(None)
    yield
    _current.reset(token)
