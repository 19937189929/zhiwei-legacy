"""压测编排：临时放宽限流与额度 → 逐级加压（读接口 / 登录 / 流式问答）→ 采集服务端水位 → 还原 → 输出结果。

为什么要先放宽：压测流量全部来自 k6 一个容器（一个 IP、31 个演示账号），不放宽的话测到的是 Nginx 与网关的
按 IP 限流、按用户限流，而不是系统本身能承受多少。被临时放宽的有：
  - Nginx 按 IP 限速（叠加 deploy/load/docker-compose.loadtest.yml 重建 Nginx）；
  - 网关按 IP、对话按用户、登录按用户名的令牌桶（在 Nacos 里改 agent.rate-limit，热更新，不重启服务）；
  - 演示企业的用户 / 部门 / 企业三级额度（问答会消耗额度，几分钟就能把部分账号用完，变成"额度不足"而不是性能问题）。
以上全部在结束时（包括中途失败）还原为压测前的值；对话服务的单用户并发舱壁（每人同时 2 个回答）不放宽。

前提：./start.sh --ops（需要 --ports 暴露的 Nacos 8848 与 Prometheus 9090），已有演示数据（企业 yunfan）。
压测会产生大量会话与消息：先 bash scripts/backup.sh --all，跑完按运维手册 §12.3 恢复。

    python scripts/load/run_load.py                                   # 三类场景，默认档位，每档 45 秒
    python scripts/load/run_load.py --only api --api-rates 100,400,800
    python scripts/load/run_load.py --only chat --chat-vus 10,30,62 --duration 60s

结果：scripts/load/results/<时间戳>/，每档一个 k6 汇总 JSON，results.json 汇总所有档位与服务端水位。
"""
from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import threading
import time
import urllib.parse
import urllib.request
from datetime import datetime
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from _secrets import mysql_cmd  # noqa: E402

ROOT = Path(__file__).resolve().parents[2]
LOAD_DIR = Path(__file__).resolve().parent
K6_IMAGE = "grafana/k6:1.4.2"
NACOS = "http://127.0.0.1:8848/nacos/v1/cs/configs"
PROMETHEUS = "http://127.0.0.1:9090/api/v1/query"
OVERRIDE = ROOT / "deploy" / "load" / "docker-compose.loadtest.yml"
RELAXED = {"capacity": 1000000, "refill-per-second": 1000000}
#: 每类场景里，被临时放宽的令牌桶在哪份 Nacos 配置里
RATE_LIMIT_CONFIGS = {
    "zhiwei-gateway.yaml": ["gateway-ip", "gateway-chat"],
    "zhiwei-chat.yaml": ["chat-user"],
    "zhiwei-user.yaml": ["login"],
}
JAVA_APPS = ["zhiwei-gateway", "zhiwei-user", "zhiwei-knowledge", "zhiwei-chat", "zhiwei-admin"]


def log(message: str) -> None:
    print(f"[{datetime.now():%H:%M:%S}] {message}", flush=True)


def sh(*args: str, check: bool = True) -> str:
    return subprocess.run(list(args), capture_output=True, text=True, encoding="utf-8", check=check).stdout.strip()


def mysql(sql: str) -> str:
    return subprocess.run([*mysql_cmd(), "-N", "--default-character-set=utf8mb4", "zhiwei_agent", "-e", sql],
                          capture_output=True, text=True, encoding="utf-8", check=True).stdout.strip()


# ---------------------------------------------------------------- 放宽与还原

class Relaxation:
    """记录压测前的原值，结束时逐项还原。"""

    def __init__(self, namespace: str, period: str):
        self.namespace = namespace
        self.period = period
        self.nacos_originals: dict[str, str] = {}
        self.quota_backup: dict[str, str] = {}
        self.compose_files = self._compose_files()

    @staticmethod
    def _compose_files() -> list[str]:
        label = sh("docker", "inspect", "zhiwei-nginx", "--format",
                   '{{index .Config.Labels "com.docker.compose.project.config_files"}}')
        # 上一次压测中途被强制结束时，标签里会留下压测覆盖文件；当成"原始配置"的话还原就还原不回去
        return [path for path in label.split(",")
                if path and Path(path).resolve() != OVERRIDE.resolve()]

    def _compose(self, *args: str, extra: list[str] | None = None) -> None:
        cmd = ["docker", "compose"]
        for path in self.compose_files + (extra or []):
            cmd += ["-f", path]
        subprocess.run(cmd + list(args), check=True, capture_output=True, text=True, encoding="utf-8")

    def _nacos_get(self, data_id: str) -> str:
        query = urllib.parse.urlencode({"dataId": data_id, "group": "DEFAULT_GROUP", "tenant": self.namespace})
        with urllib.request.urlopen(f"{NACOS}?{query}", timeout=10) as response:
            return response.read().decode("utf-8")

    def _nacos_publish(self, data_id: str, content: str) -> None:
        body = urllib.parse.urlencode({"dataId": data_id, "group": "DEFAULT_GROUP", "tenant": self.namespace,
                                       "type": "yaml", "content": content}).encode()
        with urllib.request.urlopen(NACOS, data=body, timeout=10) as response:
            if response.read() != b"true":
                raise RuntimeError(f"发布 {data_id} 失败")

    def apply(self) -> None:
        # 1) Nacos 里的令牌桶：在当前线上内容上改（保留控制台里的其他修改），还原时原样发布回去
        for data_id, buckets in RATE_LIMIT_CONFIGS.items():
            original = self._nacos_get(data_id)
            self.nacos_originals[data_id] = original
            relaxed = original
            for bucket in buckets:
                pattern = re.compile(rf"(\n\s*{bucket}:\n\s*capacity: )[\d.]+(\n\s*refill-per-second: )[\d.]+")
                relaxed, count = pattern.subn(rf"\g<1>{RELAXED['capacity']}\g<2>{RELAXED['refill-per-second']}", relaxed)
                if count != 1:
                    raise RuntimeError(f"{data_id} 里找不到 agent.rate-limit.{bucket}（先执行 python deploy/nacos/check.py --nacos 127.0.0.1:8848）")
            self._nacos_publish(data_id, relaxed)
        log("Nacos：网关 / 对话 / 登录的令牌桶已临时放宽（热更新）")
        # 2) Nginx 按 IP 限速
        self._compose("up", "-d", "--no-deps", "--wait", "nginx", extra=[str(OVERRIDE)])
        log("Nginx：按 IP 限速与连接数已临时放宽")
        # 3) 三级额度：记下原值再调高
        self.quota_backup["user"] = mysql(
            f"select concat(id, ':', monthly_limit) from user_quota where period = '{self.period}'")
        self.quota_backup["dept"] = mysql("select concat(dept_id, ':', monthly_limit) from sys_dept_quota")
        self.quota_backup["tenant"] = mysql(
            "select concat(id, ':', ifnull(token_pool_override, 'NULL')) from sys_tenant where code = 'yunfan'")
        mysql(f"update user_quota set monthly_limit = 1000000000000 where period = '{self.period}';"
              "update sys_dept_quota set monthly_limit = 1000000000000;"
              "update sys_tenant set token_pool_override = 1000000000000 where code = 'yunfan';")
        log("额度：用户 / 部门 / 企业三级额度已临时调高")
        time.sleep(25)  # 等 Nacos 推送生效、额度缓存过期

    def restore(self) -> None:
        for data_id, original in self.nacos_originals.items():
            try:
                self._nacos_publish(data_id, original)
            except Exception as exc:  # noqa: BLE001
                log(f"还原 {data_id} 失败，请手工处理：{exc}")
        if self.nacos_originals:
            log("Nacos：令牌桶已还原")
        try:
            self._compose("up", "-d", "--no-deps", "--wait", "nginx")
            rendered = sh("docker", "exec", "zhiwei-nginx", "nginx", "-T", check=False)
            if "100000r/s" in rendered:
                raise RuntimeError("Nginx 重建后仍是压测限速")
            log("Nginx：限速已还原")
        except (subprocess.CalledProcessError, RuntimeError) as exc:
            log(f"还原 Nginx 失败，请重新执行 ./start.sh：{getattr(exc, 'stderr', exc)}")
        statements = []
        for line in filter(None, self.quota_backup.get("user", "").splitlines()):
            key, value = line.split(":")
            statements.append(f"update user_quota set monthly_limit = {value} where id = {key};")
        for line in filter(None, self.quota_backup.get("dept", "").splitlines()):
            key, value = line.split(":")
            statements.append(f"update sys_dept_quota set monthly_limit = {value} where dept_id = {key};")
        for line in filter(None, self.quota_backup.get("tenant", "").splitlines()):
            key, value = line.split(":")
            statements.append(f"update sys_tenant set token_pool_override = {value} where id = {key};")
        if statements:
            mysql("".join(statements))
            log("额度：已还原为压测前的值")


# ---------------------------------------------------------------- 服务端水位

class StatsSampler(threading.Thread):
    """压测期间每 3 秒采一次 docker stats，记录每个容器的 CPU 峰值与内存峰值。"""

    def __init__(self):
        super().__init__(daemon=True)
        self.stop_event = threading.Event()
        self.cpu: dict[str, float] = {}
        self.mem: dict[str, float] = {}

    def run(self) -> None:
        while not self.stop_event.is_set():
            out = sh("docker", "stats", "--no-stream", "--format", "{{.Name}}|{{.CPUPerc}}|{{.MemUsage}}", check=False)
            for line in out.splitlines():
                parts = line.split("|")
                if len(parts) != 3 or not parts[0].startswith("zhiwei-"):
                    continue
                name, cpu, mem = parts
                try:
                    self.cpu[name] = max(self.cpu.get(name, 0.0), float(cpu.rstrip("%")))
                    self.mem[name] = max(self.mem.get(name, 0.0), _mem_mib(mem.split("/")[0].strip()))
                except ValueError:
                    continue
            self.stop_event.wait(3)

    def stop(self) -> None:
        self.stop_event.set()
        self.join(timeout=10)


def _mem_mib(text: str) -> float:
    number = float(re.sub(r"[A-Za-z]+", "", text))
    unit = re.sub(r"[\d.]+", "", text).lower()
    return number * {"gib": 1024, "mib": 1, "kib": 1 / 1024, "b": 1 / 1024 / 1024}.get(unit, 1)


def prometheus_max(expr: str, seconds: int) -> dict[str, float]:
    """压测窗口内每个服务的最大值。Prometheus 不可用时返回空。"""
    query = urllib.parse.urlencode({"query": f"max by (application) (max_over_time(({expr})[{seconds}s:5s]))"})
    try:
        with urllib.request.urlopen(f"{PROMETHEUS}?{query}", timeout=10) as response:
            data = json.loads(response.read())
    except Exception:  # noqa: BLE001
        return {}
    return {item["metric"].get("application", "?"): round(float(item["value"][1]), 3)
            for item in data.get("data", {}).get("result", [])}


# ---------------------------------------------------------------- 执行一档

def run_level(network: str, results: Path, script: str, label: str, env: dict[str, str], duration: str) -> dict:
    summary = f"{label}.json"
    cmd = ["docker", "run", "--rm", "--network", network,
           "-v", f"{LOAD_DIR}:/scripts:ro", "-v", f"{results}:/results",
           "-e", f"SUMMARY_FILE=/results/{summary}", "-e", f"DURATION={duration}"]
    for key, value in env.items():
        cmd += ["-e", f"{key}={value}"]
    cmd += [K6_IMAGE, "run", "--quiet", f"/scripts/{script}"]
    sampler = StatsSampler()
    started = time.time()
    sampler.start()
    proc = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8")
    sampler.stop()
    elapsed = int(time.time() - started) + 5
    if not (results / summary).exists():
        raise RuntimeError(f"{label} 没有产出汇总：\n{proc.stdout[-2000:]}\n{proc.stderr[-2000:]}")
    data = json.loads((results / summary).read_text(encoding="utf-8"))
    metrics = data["metrics"]

    def trend(name: str) -> dict:
        values = metrics.get(name, {}).get("values", {})
        return {k: round(values.get(k, 0), 1) for k in ("avg", "p(50)", "p(95)", "p(99)", "max")}

    def count(name: str) -> int:
        return int(metrics.get(name, {}).get("values", {}).get("count", 0))

    # setup 阶段的登录请求不算进压测：只统计带场景标签的请求
    reqs = metrics.get("http_reqs", {}).get("values", {})
    checks = metrics.get("checks", {}).get("values", {})
    result = {
        "label": label,
        "env": env,
        "requests": int(reqs.get("count", 0)),
        "rps": round(reqs.get("rate", 0), 1),
        "iterations": count("iterations"),
        "iterationRate": round(metrics.get("iterations", {}).get("values", {}).get("rate", 0), 1),
        "dropped": count("dropped_iterations"),
        "duration": trend("http_req_duration"),
        "firstByte": trend("chat_first_byte") if "chat_first_byte" in metrics else None,
        "failedRate": round(metrics.get("http_req_failed", {}).get("values", {}).get("rate", 0), 4),
        "checkPassRate": round(checks.get("rate", 0), 4),
        "rejected429": count("rejected_429"),
        "unavailable503": count("unavailable_503"),
        "serverErrors5xx": count("server_errors_5xx"),
        "streamIncomplete": count("stream_incomplete"),
        "cpuPeak": {k: v for k, v in sorted(sampler.cpu.items(), key=lambda x: -x[1])[:8]},
        "memPeakMiB": {k: round(v) for k, v in sorted(sampler.mem.items(), key=lambda x: -x[1])[:8]},
        "hikariActiveMax": prometheus_max("hikaricp_connections_active", elapsed),
        "hikariPendingMax": prometheus_max("hikaricp_connections_pending", elapsed),
        "chatStreamsMax": prometheus_max("chat_streams_active", elapsed),
    }
    log(f"{label}: {proc.stdout.strip().splitlines()[-1] if proc.stdout.strip() else '(无输出)'}")
    return result


def saturated(result: dict) -> bool:
    """已经到拐点：错误率超过 20% 或 P95 超过 10 秒，更高的档位没有意义。"""
    return result["checkPassRate"] < 0.8 or result["duration"]["p(95)"] > 10000


def main() -> int:
    parser = argparse.ArgumentParser(description="知微压测：逐级加压并采集服务端水位")
    parser.add_argument("--only", choices=["api", "login", "chat"], action="append", help="只跑指定场景，可重复")
    parser.add_argument("--api-rates", default="100,200,400,800,1200", help="读接口每秒请求数，逗号分隔")
    parser.add_argument("--login-rates", default="10,25,50,100", help="每秒登录次数，逗号分隔")
    parser.add_argument("--chat-vus", default="10,20,40,62", help="同时提问的人数，逗号分隔（最多 62 = 31 个账号 × 每人 2 个）")
    parser.add_argument("--duration", default="45s", help="每档持续时间")
    args = parser.parse_args()
    scenarios = args.only or ["api", "login", "chat"]

    network = next(iter(json.loads(sh("docker", "inspect", "zhiwei-nginx", "--format",
                                      "{{json .NetworkSettings.Networks}}")).keys()))
    namespace = sh("docker", "inspect", "zhiwei-gateway", "--format",
                   "{{range .Config.Env}}{{println .}}{{end}}").split("NACOS_NAMESPACE=")[-1].splitlines()[0] or "zhiwei-dev"
    results = LOAD_DIR / "results" / datetime.now().strftime("%Y%m%d-%H%M%S")
    results.mkdir(parents=True)
    log(f"结果目录 {results}，网络 {network}，命名空间 {namespace}")

    plan = []
    if "api" in scenarios:
        plan += [("api.js", f"api-{rate}rps", {"RATE": rate, "VUS": str(min(int(rate), 400)),
                                                "MAX_VUS": str(max(600, int(rate) * 2))}, "api")
                 for rate in args.api_rates.split(",")]
    if "login" in scenarios:
        plan += [("login.js", f"login-{rate}rps", {"RATE": rate}, "login") for rate in args.login_rates.split(",")]
    if "chat" in scenarios:
        plan += [("chat.js", f"chat-{vus}vus", {"VUS": vus}, "chat") for vus in args.chat_vus.split(",")]

    relaxation = Relaxation(namespace, datetime.now().strftime("%Y-%m"))
    collected: list[dict] = []
    stopped: set[str] = set()
    try:
        relaxation.apply()
        for script, label, env, group in plan:
            if group in stopped:
                log(f"{label}: 上一档已到拐点，跳过")
                continue
            result = run_level(network, results, script, label, env, args.duration)
            result["group"] = group
            collected.append(result)
            (results / "results.json").write_text(json.dumps(collected, ensure_ascii=False, indent=2), encoding="utf-8")
            if saturated(result):
                log(f"{label}: 已到拐点（成功率 {result['checkPassRate']:.0%}，P95 {result['duration']['p(95)']:.0f}ms），本场景不再加压")
                stopped.add(group)
            time.sleep(10)
    finally:
        relaxation.restore()
    log(f"完成：{len(collected)} 档，结果在 {results / 'results.json'}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
