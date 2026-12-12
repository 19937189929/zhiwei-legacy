"""Nacos 配置检查，两种用法。

1. 仓库内三套环境（dev / test / prod）是否结构一致：Data ID 相同、YAML 能解析、键的集合相同、Java 配置带完整性标记。
   值可以不同（连接池大小、是否开 Swagger），但"某个环境漏了一个配置项"会直接变成线上事故：
   开发环境改了键名、生产环境还是旧的，服务在生产上悄悄用代码默认值跑。CI 里执行：

       python deploy/nacos/check.py

2. 线上 Nacos 与仓库的漂移：导入任务只补缺、不覆盖已存在的配置（保护控制台里的修改），所以仓库里**新增的配置项**
   不会自动进入已部署的环境。这个模式把 Nacos 里的配置拉下来和仓库逐键比较（只比键，不比值——控制台改值是正常操作）：

       python deploy/nacos/check.py --nacos 127.0.0.1:8848            # 三个环境
       python deploy/nacos/check.py --nacos 10.0.0.5:8848 --env prod   # 只看生产
       # Nacos 开启鉴权时设置环境变量 NACOS_USERNAME / NACOS_PASSWORD

   "仓库有、Nacos 没有"的键要到控制台补上（或确认没有改过后 FORCE=1 sh deploy/nacos/import.sh <环境> 覆盖），
   有这类差异时退出码为 1；"Nacos 有、仓库没有"的键只提示（可能是控制台里临时加的，也可能是仓库里删掉的旧项）。
   不自动合并：程序改写 YAML 会丢掉配置里的注释。
"""
from __future__ import annotations

import argparse
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parent
ENVS = ("dev", "test", "prod")
#: 只允许出现在部分环境里的键（说明为什么）
ENV_ONLY = {
    "springdoc.swagger-ui.enabled": "生产环境额外关闭 Swagger 页面",
    "logging.level.com.alibaba.nacos": "生产环境压低 Nacos 客户端日志",
}


def keys(node, prefix: str = "") -> set[str]:
    if isinstance(node, dict):
        found: set[str] = set()
        for key, value in node.items():
            found |= keys(value, f"{prefix}.{key}" if prefix else str(key))
        return found
    return {prefix}


def check_repo() -> int:
    errors: list[str] = []
    data_ids = {env: sorted(p.name for p in (ROOT / env).glob("*.yaml")) for env in ENVS}
    if len({tuple(ids) for ids in data_ids.values()}) != 1:
        errors.append(f"三套环境的 Data ID 不一致：{data_ids}")
    for data_id in sorted(set().union(*data_ids.values())):
        per_env: dict[str, set[str]] = {}
        for env in ENVS:
            path = ROOT / env / data_id
            if not path.exists():
                continue
            try:
                per_env[env] = keys(yaml.safe_load(path.read_text(encoding="utf-8")) or {}) - set(ENV_ONLY)
            except yaml.YAMLError as exc:
                errors.append(f"{env}/{data_id} 不是合法的 YAML：{exc}")
        if data_id != "zhiwei-ai.yaml":
            marker = "zhiwei.config-loaded." + data_id.removesuffix(".yaml")
            for env, found in per_env.items():
                if marker not in found:
                    errors.append(f"{env}/{data_id} 缺少完整性标记 {marker}: true（Java 服务启动时靠它判断配置是否导入）")
        union = set().union(*per_env.values()) if per_env else set()
        for env, found in per_env.items():
            for missing in sorted(union - found):
                errors.append(f"{env}/{data_id} 缺少 {missing}")
    for error in errors:
        print("✗", error)
    if not errors:
        print(f"✓ {len(ENVS)} 套环境、每套 {len(data_ids['dev'])} 份配置，结构一致")
    return 1 if errors else 0


def _nacos_token(base: str) -> str | None:
    """Nacos 开启鉴权时用 NACOS_USERNAME / NACOS_PASSWORD 换 accessToken。"""
    username = os.environ.get("NACOS_USERNAME")
    if not username:
        return None
    body = urllib.parse.urlencode({"username": username, "password": os.environ.get("NACOS_PASSWORD", "")}).encode()
    with urllib.request.urlopen(f"{base}/v1/auth/login", data=body, timeout=10) as response:
        return json.loads(response.read())["accessToken"]


def _fetch(base: str, namespace: str, data_id: str, token: str | None) -> str | None:
    """读 Nacos 里的一份配置；不存在返回 None。"""
    query = {"dataId": data_id, "group": "DEFAULT_GROUP", "tenant": namespace}
    if token:
        query["accessToken"] = token
    try:
        with urllib.request.urlopen(f"{base}/v1/cs/configs?{urllib.parse.urlencode(query)}", timeout=10) as response:
            return response.read().decode("utf-8")
    except urllib.error.HTTPError as exc:
        if exc.code == 404:
            return None
        if exc.code in (401, 403):
            raise PermissionError("Nacos 开启了鉴权：请设置环境变量 NACOS_USERNAME / NACOS_PASSWORD 后重试") from exc
        raise


def check_drift(addr: str, envs: list[str]) -> int:
    base = f"http://{addr.strip().rstrip('/')}/nacos"
    try:
        token = _nacos_token(base)
    except (urllib.error.URLError, KeyError, ValueError) as exc:
        print(f"✗ 连接 / 登录 Nacos {addr} 失败：{exc}")
        return 2
    missing_total = extra_total = 0
    for env in envs:
        namespace = f"zhiwei-{env}"
        print(f"\n== {namespace}")
        for path in sorted((ROOT / env).glob("*.yaml")):
            repo_keys = keys(yaml.safe_load(path.read_text(encoding="utf-8")) or {})
            try:
                content = _fetch(base, namespace, path.name, token)
            except PermissionError as exc:
                # 没权限读不等于配置缺失：直接停下，不把 403 记成"缺少配置"
                print(f"✗ {exc}")
                return 2
            except urllib.error.URLError as exc:
                print(f"  ✗ {path.name}：读取失败 {exc}")
                missing_total += 1
                continue
            if content is None:
                print(f"  ✗ {path.name}：Nacos 里没有这份配置（sh deploy/nacos/import.sh {env} 导入）")
                missing_total += 1
                continue
            try:
                live_keys = keys(yaml.safe_load(content) or {})
            except yaml.YAMLError as exc:
                print(f"  ✗ {path.name}：Nacos 里的内容不是合法 YAML：{exc}")
                missing_total += 1
                continue
            missing = sorted(repo_keys - live_keys)
            extra = sorted(live_keys - repo_keys)
            if not missing and not extra:
                print(f"  ✓ {path.name}")
                continue
            for key in missing:
                print(f"  ✗ {path.name}：缺少 {key}（仓库里有，Nacos 里没有）")
            for key in extra:
                print(f"  ? {path.name}：多出 {key}（Nacos 里有，仓库里没有）")
            missing_total += len(missing)
            extra_total += len(extra)
    print(f"\n仓库有而 Nacos 缺的配置项 {missing_total} 个，Nacos 多出的 {extra_total} 个")
    return 1 if missing_total else 0


def main() -> int:
    # Windows 中文系统的控制台 / 管道默认 GBK，编码不了 ✓ ✗ 这类符号，会在打印第一行结果时崩溃
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(errors="replace")
    parser = argparse.ArgumentParser(description="Nacos 配置检查：仓库内三套环境一致性，或线上 Nacos 与仓库的漂移")
    parser.add_argument("--nacos", metavar="HOST:PORT", help="对比这个 Nacos 里的配置与仓库（不给则只检查仓库）")
    parser.add_argument("--env", choices=ENVS, action="append", help="只对比指定环境，可重复；默认三个环境")
    args = parser.parse_args()
    if args.nacos:
        return check_drift(args.nacos, args.env or list(ENVS))
    return check_repo()


if __name__ == "__main__":
    sys.exit(main())
