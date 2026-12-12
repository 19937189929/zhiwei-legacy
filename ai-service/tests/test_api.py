"""接口字段：/v1/config 查看企业配置缓存、/v1/config/invalidate 丢弃缓存，/health 返回 nacos 状态。

直接调用路由函数而不走 lifespan：避免测试时真的去连 RabbitMQ / Nacos。
"""
from app.api.config import get_config, invalidate_config
from app.api.health import health
from app.container import container
from app.schemas.chat import ConfigInvalidatePayload
from app.services.runtime_config import AgentRuntimeConfig, _Entry


async def test_config_cache_can_be_inspected_and_invalidated(monkeypatch):
    runtime = container.runtime
    monkeypatch.setattr(runtime, "_entries", {"88": _Entry(AgentRuntimeConfig(tenant_id="88", version=5), 1e18)})

    data = await get_config(tenant_id="88")
    assert data["cached"] is True and data["version"] == 5 and data["provider"]["mode"] == "offline"
    assert data["instance"] == f"{container.settings.register_ip}:{container.settings.register_port}"
    # 返回里绝不出现 API 密钥字段
    assert "llmApiKey" not in str(data)

    dropped = await invalidate_config(ConfigInvalidatePayload(tenant_id="88"))
    assert dropped["dropped"] is True
    assert (await get_config(tenant_id="88"))["cached"] is False


async def test_health_reports_nacos_status():
    data = await health()
    assert data["nacos"] in {"registered", "disabled", "unavailable"}
    assert data["instance"] == container.settings.instance_address


async def test_rechunk_endpoints_start_report_and_reject_duplicates(monkeypatch):
    """POST 启动后台任务（202 的返回体）、重复启动 409 带上正在跑的任务、GET 查进度。"""
    import asyncio

    import pytest
    from fastapi import HTTPException

    from app.api.index import rechunk, rechunk_status
    from app.services.ingestion import RechunkJob

    ingestion = container.ingestion
    gate = asyncio.Event()

    async def fake_rechunk(knowledge_base_id=None, concurrency=4, job=None):
        job.total = 3
        await gate.wait()
        job.processed = job.rechunked = 3
        job.status = "succeeded"
        return job.to_dict()

    monkeypatch.setattr(ingestion, "rechunk", fake_rechunk)
    monkeypatch.setattr(ingestion, "_rechunk_job", None)

    assert (await rechunk_status()) == {"status": "none"}
    started = await rechunk(kb_id="7", concurrency=2)
    assert started["status"] == "running" and started["knowledgeBaseId"] == "7" and started["concurrency"] == 2

    with pytest.raises(HTTPException) as conflict:
        await rechunk(kb_id=None, concurrency=4)
    assert conflict.value.status_code == 409 and conflict.value.detail["id"] == started["id"]

    gate.set()
    await ingestion._rechunk_task
    done = await rechunk_status()
    assert done["id"] == started["id"] and done["status"] == "succeeded" and done["processed"] == 3
    assert isinstance(ingestion.rechunk_status(), RechunkJob)
