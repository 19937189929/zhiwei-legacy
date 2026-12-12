"""健康检查接口，供容器编排与运维探活，不做鉴权。"""
from __future__ import annotations

from fastapi import APIRouter

from app.container import container
from app.core import config as config_module

router = APIRouter(tags=["health"])


@router.get("/health")
async def health() -> dict:
    """Kubernetes / Nginx 健康检查。不要求内部令牌。

    Returns:
        status: 固定 ``ok``，能返回即进程存活。
        agentConfig: 按企业缓存的 Agent 配置数（模型服务由每家企业自己接入，在线 / 离线是企业维度的，不再是实例维度）。
        rabbitmq: MQ 消费者是否已连上并开始消费；未启用 MQ 时为 false。
        nacos: ``registered`` 已注册且心跳正常 / ``disabled`` 未启用 / ``unavailable`` 注册或心跳失败（后台重试中）。
        instance: 注册到 Nacos 的 ``ip:port``，多实例部署时据此区分是哪一台。
        vectorStore: ``milvus`` / ``local``；vectorStoreStatus: Milvus 连通时为 ``ok``，否则 ``unavailable``。
        nacosConfig: 启动时读取 Nacos 配置的结果：``loaded:<命名空间>/<Data ID>:<键数>`` / ``missing:...`` /
            ``failed:...`` / ``disabled``。不是 ``loaded`` 时，服务在用环境变量与代码默认值运行。
    """
    store = container.store
    status = store.status() if hasattr(store, "status") else "ok"
    return {
        "status": "ok",
        "agentConfig": {"cachedTenants": container.runtime.cached_tenants},
        "rabbitmq": container.worker.connected,
        "nacos": container.discovery.status,
        "instance": container.settings.instance_address,
        "vectorStore": container.settings.vector_store,
        "vectorStoreStatus": status,
        "nacosConfig": config_module.NACOS_CONFIG_STATUS,
    }
