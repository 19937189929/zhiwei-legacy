#!/usr/bin/env bash
# 端到端测试：开通测试企业后，依次执行 scripts/e2e_*.py。
#
# 前提：系统已用 ./start.sh --ports 启动（测试会直连 127.0.0.1 上的网关与内部端口），宿主机有 Python 3.10+。
# 测试会修改数据（停用企业、调整部门、写入测试文档），不要对生产环境执行；跑完需要干净的演示环境时执行
# ./start.sh reset && ./start.sh。
#
#   bash scripts/run_e2e.sh             全部
#   bash scripts/run_e2e.sh rbac quota  只跑指定的套件
set -uo pipefail
cd "$(dirname "$0")/.."

# 不能只看命令是否存在：Windows 上的 python3 可能是应用商店的占位程序，存在但一执行就退出
PY=${PYTHON:-}
if [ -z "$PY" ]; then
  for candidate in python3 python; do
    if "$candidate" -c "import sys; sys.exit(0 if sys.version_info >= (3, 10) else 1)" >/dev/null 2>&1; then
      PY=$candidate; break
    fi
  done
fi
[ -n "$PY" ] || { echo "没有找到可用的 Python 3.10+（可用环境变量 PYTHON 指定）"; exit 1; }
"$PY" -c "import httpx, mcp" 2>/dev/null || "$PY" -m pip install -q httpx "mcp>=2.3"

SUITES=("$@")
[ ${#SUITES[@]} -eq 0 ] && SUITES=(rbac lifecycle quota reliability consistency authz_probe agent_tenant mcp)

echo "==> 开通测试企业（acme / partner）"
"$PY" scripts/e2e_fixture.py || exit 1

failed=()
for suite in "${SUITES[@]}"; do
  echo
  echo "==> e2e_${suite}"
  if ! PYTHONIOENCODING=utf-8 "$PY" -X utf8 "scripts/e2e_${suite}.py"; then
    failed+=("$suite")
  fi
done

echo
if [ ${#failed[@]} -eq 0 ]; then
  echo "全部通过：${SUITES[*]}"
else
  echo "失败：${failed[*]}"
  exit 1
fi
