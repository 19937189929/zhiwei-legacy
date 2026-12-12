"""运维与 e2e 脚本共用：读取部署用的账号密码，拼出带密码的 docker exec 命令。

取值顺序与 docker-compose.yml 一致：同名环境变量 > 项目根目录的 .env > 默认值。
start.sh 首次部署会生成随机密码写进 .env，脚本里不能再写死 zhiwei123 / Admin@123456。
密码经 MYSQL_PWD / REDISCLI_AUTH 传进容器，不出现在命令行参数里。
"""
from __future__ import annotations

import os
from pathlib import Path

_ENV_FILE = Path(__file__).resolve().parents[1] / ".env"


def _dotenv() -> dict[str, str]:
    if not _ENV_FILE.exists():
        return {}
    values: dict[str, str] = {}
    for line in _ENV_FILE.read_text(encoding="utf-8").splitlines():
        if "=" in line and not line.lstrip().startswith("#"):
            key, _, value = line.partition("=")
            values[key.strip()] = value.strip()
    return values


_FILE = _dotenv()


def env(name: str, default: str) -> str:
    return os.environ.get(name) or _FILE.get(name) or default


MYSQL_PASSWORD = env("MYSQL_PASSWORD", "zhiwei123")
REDIS_PASSWORD = env("REDIS_PASSWORD", "zhiwei123")
RABBITMQ_USER = env("RABBITMQ_USER", "zhiwei")
RABBITMQ_PASSWORD = env("RABBITMQ_PASSWORD", "zhiwei123")
#: 平台超管 admin 的密码（compose 里传给账号服务的 SEED_ADMIN_PASSWORD）
ADMIN_PASSWORD = env("ADMIN_PASSWORD", "Admin@123456")


def mysql_cmd(container: str = "zhiwei-mysql", interactive: bool = True) -> list[str]:
    """``docker exec [-i] -e MYSQL_PWD=... <容器> mysql -uroot``，后面接 mysql 自己的参数。"""
    cmd = ["docker", "exec"]
    if interactive:
        cmd.append("-i")
    return cmd + ["-e", f"MYSQL_PWD={MYSQL_PASSWORD}", container, "mysql", "-uroot"]


def redis_cmd(container: str = "zhiwei-redis") -> list[str]:
    """``docker exec -e REDISCLI_AUTH=... <容器> redis-cli``，后面接 redis 命令。"""
    return ["docker", "exec", "-e", f"REDISCLI_AUTH={REDIS_PASSWORD}", container, "redis-cli"]
