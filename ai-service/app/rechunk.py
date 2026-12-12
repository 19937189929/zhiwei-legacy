"""命令行：按当前切片规则重新切分已就绪的文档（后台任务，边跑边显示进度）。

在 AI 服务容器里执行（复用容器里的内部令牌，经本机 8000 端口调用 ``/v1/index/rechunk``）：

    docker exec zhiwei-ai python -m app.rechunk                       # 全平台，等到跑完
    docker exec zhiwei-ai python -m app.rechunk --kb <知识库ID>
    docker exec zhiwei-ai python -m app.rechunk --concurrency 8       # 同时处理 8 篇（默认 4，最多 16）
    docker exec zhiwei-ai python -m app.rechunk --no-wait             # 只启动，不等；之后再用 --status 查
    docker exec zhiwei-ai python -m app.rechunk --status              # 查看当前 / 最近一次任务

改了切片规则（``app/services/chunker.py``）、``CHUNK_SIZE`` / ``CHUNK_OVERLAP``、领域词典或向量模型后执行一次；
新上传的文档自动按新规则切分，不需要这一步。任务在 AI 服务进程里跑，命令行断开不影响任务；
AI 服务重启会中断任务，重新执行即可（覆盖写入，幂等）。
"""
from __future__ import annotations

import argparse
import sys
import time

import httpx

from app.core.config import settings

_POLL_SECONDS = 2.0


def _print_summary(job: dict) -> None:
    print(f"文档 {job['total']} 篇：成功 {job['rechunked']}，失败 {job['failed']}；"
          f"片段数 {job['chunksBefore']} -> {job['chunksAfter']}；耗时 {job['elapsedSeconds']} 秒（并发 {job['concurrency']}）")
    for failure in job.get("failures", []):
        print(f"  失败 {failure['documentId']}: {failure['error']}")
    if job.get("error"):
        print(f"任务中断：{job['error']}")


def main() -> int:
    parser = argparse.ArgumentParser(description="按当前切片规则重新切分已就绪的文档")
    parser.add_argument("--kb", help="只处理这个知识库 ID，默认全平台")
    parser.add_argument("--concurrency", type=int, default=4, help="同时处理的文档数（1-16，默认 4）")
    parser.add_argument("--no-wait", action="store_true", help="只启动后台任务，不等待结束")
    parser.add_argument("--status", action="store_true", help="只查看当前 / 最近一次任务")
    parser.add_argument("--url", default=f"http://127.0.0.1:{settings.port}", help="AI 服务地址")
    args = parser.parse_args()

    headers = {"X-Internal-Token": settings.internal_token}
    endpoint = f"{args.url}/v1/index/rechunk"
    with httpx.Client(headers=headers, timeout=10) as client:
        if args.status:
            job = client.get(endpoint).raise_for_status().json()
            if job.get("status") == "none":
                print("本实例启动后还没有执行过重新切片")
                return 0
            print(f"任务 {job['id']}：{job['status']}，进度 {job['processed']}/{job['total']}")
            _print_summary(job)
            return 0

        params: dict[str, str | int] = {"concurrency": args.concurrency}
        if args.kb:
            params["kb_id"] = args.kb
        response = client.post(endpoint, params=params)
        if response.status_code == 409:
            job = response.json()["detail"]
            print(f"已有任务 {job['id']} 在进行中（{job['processed']}/{job['total']}），等它结束后再执行；"
                  f"查看进度：python -m app.rechunk --status")
            return 2
        job = response.raise_for_status().json()
        print(f"已启动任务 {job['id']}（并发 {job['concurrency']}）")
        if args.no_wait:
            return 0

        last = None
        while job["status"] == "running":
            time.sleep(_POLL_SECONDS)
            job = client.get(endpoint).raise_for_status().json()
            progress = (job["processed"], job["total"])
            if progress != last and job["total"]:
                print(f"  进度 {job['processed']}/{job['total']}（成功 {job['rechunked']}，失败 {job['failed']}）")
                last = progress
        _print_summary(job)
        return 0 if job["status"] == "succeeded" else 1


if __name__ == "__main__":
    sys.exit(main())
