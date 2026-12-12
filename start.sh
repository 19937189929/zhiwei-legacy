#!/usr/bin/env bash
# 知微一键启动：检查环境 → 首次运行生成随机密钥 → 构建并启动全部容器 → 等待就绪 → 生成演示数据 → 打印访问地址。
#
#   ./start.sh                 启动（首次约 10~20 分钟：拉镜像 + 编译 + 生成演示数据，之后约 2 分钟）
#   ./start.sh --no-demo       不生成演示数据（系统里只有平台超管，和真实上线一样）
#   ./start.sh --ports         额外把内部端口映射到 127.0.0.1（RabbitMQ / Nacos / MinIO 控制台、Swagger、跑测试）
#   ./start.sh --trace         同时启动 SkyWalking 链路追踪（自动给 Java 服务挂 agent）
#   ./start.sh --monitor       同时启动 Prometheus + Grafana 监控告警
#   ./start.sh --tools         同时启动 Attu（Milvus 向量库管理界面）与 Kibana（Elasticsearch 管理界面）
#   ./start.sh --ops           以上四项全部打开：所有运维界面都能访问
#   ./start.sh --dev           只启动基础设施（Java / Python / 前端在宿主机运行，见 docs/development.md）
#   ./start.sh --cn            使用国内镜像源加速构建（Maven / npm / pip）
#   ./start.sh --pull          不在本机编译，直接拉取预构建镜像（需要先在 .env 中设置 ZHIWEI_IMAGE_PREFIX）
#   ./start.sh stop            停止（保留数据）
#   ./start.sh reset           停止并删除全部数据（会再次确认）
#   ./start.sh logs [服务名]   查看日志
#   ./start.sh status          查看状态
#   ./start.sh ui              列出所有运维界面的地址、账号密码与是否已开启
set -euo pipefail
cd "$(dirname "$0")"

DEMO=1; PORTS=0; DEV=0; CN=0; PULL=0; TRACE=0; MONITOR=0; TOOLS=0; CMD=up
for arg in "$@"; do
  case "$arg" in
    --no-demo) DEMO=0 ;;
    --ports) PORTS=1 ;;
    --trace) TRACE=1 ;;
    --monitor) MONITOR=1 ;;
    --tools) TOOLS=1 ;;
    --ops) PORTS=1; TRACE=1; MONITOR=1; TOOLS=1 ;;
    --dev) DEV=1; PORTS=1; DEMO=0 ;;
    --cn) CN=1 ;;
    --pull) PULL=1 ;;
    stop|reset|logs|status|ui) CMD=$arg ;;
    -h|--help) sed -n '2,19p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) [ "$CMD" = logs ] || { echo "未知参数：$arg（./start.sh --help 查看用法）"; exit 1; } ;;
  esac
done

red() { printf '\033[31m%s\033[0m\n' "$*"; }
green() { printf '\033[32m%s\033[0m\n' "$*"; }
step() { printf '\n\033[36m==> %s\033[0m\n' "$*"; }

# ------------------------------------------------------------------ 环境检查
if ! command -v docker >/dev/null 2>&1; then
  red "没有找到 docker。请先安装 Docker Desktop（Windows / macOS）或 Docker Engine（Linux）。"
  exit 1
fi
if ! docker info >/dev/null 2>&1; then
  red "Docker 没有运行（或当前用户没有权限）。请启动 Docker Desktop，Linux 上可执行：sudo systemctl start docker"
  exit 1
fi
COMPOSE_VERSION=$(docker compose version --short 2>/dev/null || echo 0)
version_ge() { [ "$(printf '%s\n%s' "$2" "$1" | sort -V | head -n1)" = "$2" ]; }
if ! version_ge "${COMPOSE_VERSION#v}" "2.24.0"; then
  red "需要 Docker Compose 2.24 或更高版本，当前是 ${COMPOSE_VERSION}。请升级 Docker Desktop 或 compose 插件。"
  exit 1
fi

FILES=(-f docker-compose.yml)
[ "$PORTS" = 1 ] && FILES+=(-f docker-compose.ports.yml)
[ "$DEV" = 1 ] && FILES+=(-f docker-compose.dev.yml)
compose() { docker compose "${FILES[@]}" "$@"; }
# 本次启动要带上的可选组件；停止、重置、查看状态时带上全部，保证可选组件也一起处理
PROFILES=()
[ "$TRACE" = 1 ] && PROFILES+=(--profile trace)
[ "$MONITOR" = 1 ] && PROFILES+=(--profile monitor)
[ "$TOOLS" = 1 ] && PROFILES+=(--profile tools)
ALL_PROFILES=(--profile demo --profile trace --profile monitor --profile tools)
# 开启链路追踪时 Java 服务的启动脚本据此挂 SkyWalking agent（见 deploy/backend-entrypoint.sh）
if [ "$TRACE" = 1 ]; then export SKYWALKING_COLLECTOR=skywalking-oap:11800; else export SKYWALKING_COLLECTOR=; fi

# 只读取需要的几个值：.env 是 docker compose 的格式（值可以含空格、不加引号），不能当 shell 脚本 source
env_value() { [ -f .env ] && sed -n "s/^$1=//p" .env | tail -n1 | tr -d '\r'; return 0; }
env_or() { local value; value=$(env_value "$1"); echo "${value:-$2}"; }

# ------------------------------------------------------------------ 运维界面清单
running() { docker ps --format '{{.Names}}' | grep -qx "$1"; }
# 按显示宽度补空格：printf 的 %-20s 按字节算，中文会把表格挤歪。
# 固定按字节计算（LC_ALL=C，与终端的 locale 无关）：中文和全角标点在 UTF-8 里占 3 字节、显示占 2 格
pad() {
  local LC_ALL=C
  local text=$1 width=$2 ascii
  ascii=${text//[^[:ascii:]]/}
  local shown=$(( ${#ascii} + (${#text} - ${#ascii}) * 2 / 3 ))
  printf '%s%*s' "$text" $(( width > shown ? width - shown : 1 )) ''
}
ui_row() {
  # 名称 地址 账号 容器 需要发布的容器端口（为空表示不需要） 开启方式
  local state
  if running "$4" && { [ -z "$5" ] || docker port "$4" "$5" >/dev/null 2>&1; }; then
    state="$(green '可访问')"
  else
    state="未开启：./start.sh $6"
  fi
  printf ' %s%s%s%s\n' "$(pad "$1" 18)" "$(pad "$2" 40)" "$(pad "$3" 30)" "$state"
}
print_ui() {
  local rabbit_user rabbit_pass minio_user minio_pass grafana_pass
  rabbit_user=$(env_or RABBITMQ_USER zhiwei); rabbit_pass=$(env_or RABBITMQ_PASSWORD zhiwei123)
  minio_user=$(env_or MINIO_ACCESS_KEY zhiwei); minio_pass=$(env_or MINIO_SECRET_KEY zhiwei123456)
  grafana_pass=$(env_or GRAFANA_PASSWORD admin)
  echo
  green " 运维界面（除知微本身外都只绑定 127.0.0.1，只能在本机打开；账号密码取自 .env）"
  printf ' %s%s%s%s\n' "$(pad 名称 18)" "$(pad 地址 40)" "$(pad '账号 / 密码' 30)" "状态"
  ui_row "知微" "http://localhost:$(env_or ZHIWEI_PORT 8686)" "见上方演示账号" zhiwei-nginx "" ""
  ui_row "RabbitMQ 管理台" "http://127.0.0.1:15672" "$rabbit_user / $rabbit_pass" zhiwei-rabbitmq 15672 --ports
  ui_row "Nacos 控制台" "http://127.0.0.1:8848/nacos" "未开启鉴权，直接进入" zhiwei-nacos 8848 --ports
  ui_row "MinIO 控制台" "http://127.0.0.1:9021" "$minio_user / $minio_pass" zhiwei-minio 9001 --ports
  ui_row "Milvus WebUI" "http://127.0.0.1:9091/webui" "无需登录" zhiwei-milvus 9091 --ports
  ui_row "Attu（Milvus）" "http://127.0.0.1:$(env_or ATTU_PORT 3001)" "地址已预填，点连接" zhiwei-attu "" --tools
  ui_row "Kibana（ES）" "http://127.0.0.1:$(env_or KIBANA_PORT 5601)" "无需登录（ES 未开鉴权）" zhiwei-kibana "" --tools
  ui_row "SkyWalking" "http://127.0.0.1:$(env_or SKYWALKING_UI_PORT 8088)" "无需登录" zhiwei-skywalking-ui "" --trace
  ui_row "Prometheus" "http://127.0.0.1:$(env_or PROMETHEUS_PORT 9090)" "无需登录" zhiwei-prometheus "" --monitor
  ui_row "Grafana" "http://127.0.0.1:$(env_or GRAFANA_PORT 3000)" "admin / $grafana_pass" zhiwei-grafana "" --monitor
  ui_row "Swagger 账号" "http://127.0.0.1:8081/swagger-ui.html" "无需登录" zhiwei-user 8081 --ports
  ui_row "Swagger 知识" "http://127.0.0.1:8082/swagger-ui.html" "无需登录" zhiwei-knowledge 8082 --ports
  ui_row "Swagger 对话" "http://127.0.0.1:8083/swagger-ui.html" "无需登录" zhiwei-chat 8083 --ports
  ui_row "Swagger 运营" "http://127.0.0.1:8085/swagger-ui.html" "无需登录" zhiwei-admin 8085 --ports
  ui_row "AI 服务接口文档" "http://127.0.0.1:8000/docs" "无需登录" zhiwei-ai 8000 --ports
  # SkyWalking 开着、但 Java 服务没挂 agent 时页面是空的：提示用 --trace 重新启动
  if running zhiwei-skywalking-ui && running zhiwei-chat \
     && ! docker inspect zhiwei-chat --format '{{range .Config.Env}}{{println .}}{{end}}' | grep -q '^SW_AGENT_COLLECTOR_BACKEND_SERVICES=.\+'; then
    red " 注意：SkyWalking 已启动，但 Java 服务没有挂 agent，页面会显示 No Data。用 ./start.sh --trace 重新启动。"
  fi
  echo " Elasticsearch 本身只有 REST 接口，管理界面是 Kibana（--tools）；不想开容器时可用 http://127.0.0.1:9200/_cat/indices?v 看索引；"
  echo " MySQL（127.0.0.1:3307）、Redis（127.0.0.1:6379）用 DBeaver / Navicat / Another Redis Desktop Manager 等客户端连接。"
}

case "$CMD" in
  stop) compose "${ALL_PROFILES[@]}" down; green "已停止，数据保留。重新启动：./start.sh"; exit 0 ;;
  status) compose "${ALL_PROFILES[@]}" ps; exit 0 ;;
  ui) print_ui; exit 0 ;;
  logs) shift_args=(); for a in "$@"; do [ "$a" != logs ] && shift_args+=("$a"); done
        compose logs -f --tail 200 "${shift_args[@]}"; exit 0 ;;
  reset)
    read -r -p "将删除全部数据（数据库、文件、索引），不可恢复。输入 yes 确认：" answer
    [ "$answer" = yes ] || { echo "已取消"; exit 1; }
    compose "${ALL_PROFILES[@]}" down -v; green "已删除全部数据。重新部署：./start.sh"; exit 0 ;;
esac

# ------------------------------------------------------------------ 内存
MEM_KB=$(docker info --format '{{.MemTotal}}' 2>/dev/null || echo 0)
MEM_GB=$(( MEM_KB / 1024 / 1024 / 1024 ))
if [ "$DEV" = 0 ] && [ "$MEM_GB" -gt 0 ] && [ "$MEM_GB" -lt 8 ]; then
  red "Docker 可用内存只有 ${MEM_GB}GB，完整部署至少需要 8GB（推荐 12GB）。"
  red "Docker Desktop：Settings → Resources → Memory 调大后重试。"
  exit 1
fi

# ------------------------------------------------------------------ 首次运行：生成 .env
if [ ! -f .env ]; then
  step "首次运行：生成 .env（随机密钥）"
  rand() { LC_ALL=C tr -dc 'A-Za-z0-9' </dev/urandom 2>/dev/null | head -c "$1" || true; }
  cp .env.example .env
  set_env() {
    local key=$1 value=$2
    if grep -q "^${key}=" .env; then
      sed -i.bak "s|^${key}=.*|${key}=${value}|" .env && rm -f .env.bak
    else
      echo "${key}=${value}" >> .env
    fi
  }
  if [ "$DEV" = 1 ]; then
    # 开发模式：宿主机上的服务按 application.yml 的默认密码连接中间件，保留 .env.example 的默认值（端口只绑 127.0.0.1）
    green "已生成 .env（开发模式沿用默认密码，与各服务的本地默认配置一致）。"
  else
    set_env JWT_SECRET "$(rand 48)"
    set_env INTERNAL_TOKEN "$(rand 32)"
    set_env MYSQL_PASSWORD "$(rand 20)"
    set_env REDIS_PASSWORD "$(rand 20)"
    set_env RABBITMQ_PASSWORD "$(rand 20)"
    set_env MINIO_SECRET_KEY "$(rand 24)"
    set_env GRAFANA_PASSWORD "$(rand 16)"
    green "已生成 .env：数据库、缓存、消息队列、对象存储的密码与签名密钥都是随机的。"
  fi
fi
if [ "$CN" = 1 ]; then
  grep -q '^MAVEN_MIRROR=' .env || {
    echo 'MAVEN_MIRROR=https://maven.aliyun.com/repository/public'
    echo 'NPM_REGISTRY=https://registry.npmmirror.com'
    echo 'PIP_INDEX_URL=https://mirrors.aliyun.com/pypi/simple/'
  } >> .env
fi
PORT=$(env_value ZHIWEI_PORT); PORT=${PORT:-8686}
ADMIN_PASSWORD=$(env_value ADMIN_PASSWORD); ADMIN_PASSWORD=${ADMIN_PASSWORD:-Admin@123456}

# ------------------------------------------------------------------ 启动
if [ "$DEV" = 1 ]; then
  step "启动基础设施（开发模式）"
  compose up -d --wait
  green "基础设施已就绪。按 docs/development.md 在宿主机启动 Java、Python 与前端。"
  if [ "$(env_value MYSQL_PASSWORD)" != zhiwei123 ]; then
    red "注意：.env 里的中间件密码不是默认值，宿主机上的服务启动前要设置同名环境变量（MYSQL_PASSWORD、REDIS_PASSWORD、RABBITMQ_PASSWORD、MINIO_SECRET_KEY）。"
  fi
  exit 0
fi

if [ "$PULL" = 1 ]; then
  step "拉取预构建镜像"
  compose pull
  step "启动全部服务（首次约 2~3 分钟）"
  compose ${PROFILES[@]+"${PROFILES[@]}"} up -d --wait --no-build
else
  step "构建并启动全部服务（首次需要拉取镜像并编译，约 10~15 分钟）"
  compose ${PROFILES[@]+"${PROFILES[@]}"} up -d --build --wait
fi

# ------------------------------------------------------------------ 演示数据
if [ "$DEMO" = 1 ]; then
  step "生成演示数据（经公开接口模拟一家企业的日常使用，首次约 7 分钟；已有数据时跳过）"
  compose --profile demo run --rm seed
fi

URL="http://localhost:${PORT}"
echo
green "=================================================================="
green " 知微已启动：${URL}"
green "=================================================================="
echo " 平台超管      企业编码 zhiwei   用户名 admin    密码 ${ADMIN_PASSWORD}"
if [ "$DEMO" = 1 ]; then
  echo " 演示员工      企业编码 yunfan   用户名 li_na    密码 Demo@123456"
  echo " 演示管理员    企业编码 yunfan   用户名 zhou_my  密码 Demo@123456"
  echo " 全部演示账号与演示路线：docs/demo-data.md"
fi
echo
echo " 大模型由每家企业自己接入：企业管理员登录 → 控制台「Agent 配置」→ 模型服务，填写接口地址、API 密钥和模型名，"
echo " 保存后立即生效；没有接入的企业以离线模式运行（抽取式回答）。"
echo " 停止：./start.sh stop    日志：./start.sh logs [服务名]    清空数据：./start.sh reset"
if [ "$PORTS" = 1 ] || [ "${#PROFILES[@]}" -gt 0 ]; then
  print_ui
else
  echo " 运维界面（RabbitMQ、Nacos、MinIO、SkyWalking、Grafana、Attu、Swagger）：./start.sh --ops 全部打开，./start.sh ui 查看地址与账号"
fi
