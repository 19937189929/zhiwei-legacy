"""检索库运维接口（内部令牌）。"""
from __future__ import annotations

from fastapi import APIRouter, Depends, HTTPException, Query

from app.container import container
from app.core.security import require_internal_token
from app.services.ingestion import RechunkRunningError

router = APIRouter(prefix="/v1/index", tags=["index"], dependencies=[Depends(require_internal_token)])


@router.post("/rechunk", status_code=202)
async def rechunk(kb_id: str | None = None, concurrency: int = Query(4, ge=1, le=16)) -> dict:
    """在后台按当前切片规则重新切分已就绪的文档，立即返回任务（``?kb_id=`` 只处理一个知识库）。

    改了切片规则、``CHUNK_SIZE`` / ``CHUNK_OVERLAP``、领域词典或向量模型后执行一次。进度用 ``GET /v1/index/rechunk`` 查；
    已有任务在跑时返回 409 和那个任务的进度。命令行入口见 ``python -m app.rechunk``。
    """
    try:
        job = container.ingestion.start_rechunk(kb_id, concurrency)
    except RechunkRunningError as exc:
        raise HTTPException(status_code=409, detail=exc.job.to_dict()) from exc
    return job.to_dict()


@router.get("/rechunk")
async def rechunk_status() -> dict:
    """当前或最近一次重新切片任务的进度；本实例启动后还没跑过时 ``status`` 为 ``none``。"""
    job = container.ingestion.rechunk_status()
    return job.to_dict() if job else {"status": "none"}


@router.post("/reconcile")
async def reconcile() -> dict:
    """立即执行一轮检索库对账，返回 ``{checked, removed}``。平时由后台任务定期执行。"""
    return await container.reconciler.reconcile_once()
