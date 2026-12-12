# 知微一键启动（Windows PowerShell 版，功能与 start.sh 相同）
#
#   .\start.ps1                 启动（首次约 10~20 分钟，之后约 2 分钟）
#   .\start.ps1 -NoDemo         不生成演示数据
#   .\start.ps1 -Ports          额外把内部端口映射到 127.0.0.1（RabbitMQ / Nacos / MinIO 控制台、Swagger）
#   .\start.ps1 -Trace          同时启动 SkyWalking 链路追踪（自动给 Java 服务挂 agent）
#   .\start.ps1 -Monitor        同时启动 Prometheus + Grafana
#   .\start.ps1 -Tools          同时启动 Attu（Milvus 管理界面）
#   .\start.ps1 -Ops            以上四项全部打开
#   .\start.ps1 -Dev            只启动基础设施（本地开发）
#   .\start.ps1 -Cn             使用国内镜像源加速构建
#   .\start.ps1 -Pull           直接拉取预构建镜像
#   .\start.ps1 stop | reset | status | logs [服务名]
#   .\start.ps1 ui              列出所有运维界面的地址、账号密码与是否已开启
#
# 双击 start.cmd 等价于执行 .\start.ps1。
param(
    [Parameter(Position = 0)][ValidateSet('up', 'stop', 'reset', 'status', 'logs', 'ui')][string]$Command = 'up',
    [Parameter(Position = 1)][string]$Service = '',
    [switch]$NoDemo, [switch]$Ports, [switch]$Dev, [switch]$Cn, [switch]$Pull,
    [switch]$Trace, [switch]$Monitor, [switch]$Tools, [switch]$Ops
)
$ErrorActionPreference = 'Stop'
Set-Location -Path $PSScriptRoot
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

function Step($m) { Write-Host "`n==> $m" -ForegroundColor Cyan }
function Ok($m) { Write-Host $m -ForegroundColor Green }
function Fail($m) { Write-Host $m -ForegroundColor Red; exit 1 }

if ($Dev) { $Ports = $true; $NoDemo = $true }
if ($Ops) { $Ports = $true; $Trace = $true; $Monitor = $true; $Tools = $true }

# ------------------------------------------------------------------ 环境检查
if (-not (Get-Command docker -ErrorAction SilentlyContinue)) {
    Fail '没有找到 docker。请先安装 Docker Desktop：https://www.docker.com/products/docker-desktop/'
}
docker info *> $null
if ($LASTEXITCODE -ne 0) { Fail 'Docker 没有运行。请先启动 Docker Desktop，等左下角显示 Engine running 后重试。' }
$composeVersion = (docker compose version --short 2>$null) -replace '^v', ''
if (-not $composeVersion -or [version]($composeVersion -replace '[^0-9.].*$', '') -lt [version]'2.24.0') {
    Fail "需要 Docker Compose 2.24 或更高版本，当前是 $composeVersion。请升级 Docker Desktop。"
}

$files = @('-f', 'docker-compose.yml')
if ($Ports) { $files += @('-f', 'docker-compose.ports.yml') }
if ($Dev) { $files += @('-f', 'docker-compose.dev.yml') }
function Compose { & docker compose @files @args; if ($LASTEXITCODE -ne 0) { Fail "docker compose $args 执行失败" } }
# 本次启动要带上的可选组件；停止、重置、查看状态时带上全部
$profiles = @()
if ($Trace) { $profiles += @('--profile', 'trace') }
if ($Monitor) { $profiles += @('--profile', 'monitor') }
if ($Tools) { $profiles += @('--profile', 'tools') }
$allProfiles = @('--profile', 'demo', '--profile', 'trace', '--profile', 'monitor', '--profile', 'tools')
# 开启链路追踪时 Java 服务的启动脚本据此挂 SkyWalking agent（见 deploy/backend-entrypoint.sh）
$env:SKYWALKING_COLLECTOR = if ($Trace) { 'skywalking-oap:11800' } else { '' }

function EnvValue([string]$key, [string]$default) {
    if (Test-Path .env) {
        foreach ($line in Get-Content .env -Encoding UTF8) {
            if ($line -match "^$key=(.+)$") { $default = $Matches[1].Trim() }
        }
    }
    $default
}

# ------------------------------------------------------------------ 运维界面清单
# 按显示宽度补空格：中文按两格宽，否则表格会挤歪
function Pad([string]$text, [int]$width) {
    $shown = 0; foreach ($ch in $text.ToCharArray()) { $shown += $(if ([int]$ch -gt 127) { 2 } else { 1 }) }
    $text + (' ' * [math]::Max(1, $width - $shown))
}
function PrintUi {
    $running = @(docker ps --format '{{.Names}}')
    function Row($name, $url, $account, $container, $port, $how) {
        $ok = $running -contains $container
        if ($ok -and $port) { docker port $container $port *> $null; $ok = ($LASTEXITCODE -eq 0) }
        $state = if ($ok) { '可访问' } else { "未开启：.\start.ps1 $how" }
        Write-Host (' ' + (Pad $name 18) + (Pad $url 40) + (Pad $account 30)) -NoNewline
        if ($ok) { Write-Host $state -ForegroundColor Green } else { Write-Host $state }
    }
    $rabbit = "$(EnvValue RABBITMQ_USER zhiwei) / $(EnvValue RABBITMQ_PASSWORD zhiwei123)"
    $minio = "$(EnvValue MINIO_ACCESS_KEY zhiwei) / $(EnvValue MINIO_SECRET_KEY zhiwei123456)"
    Write-Host ''
    Ok ' 运维界面（除知微本身外都只绑定 127.0.0.1，只能在本机打开；账号密码取自 .env）'
    Write-Host (' ' + (Pad '名称' 18) + (Pad '地址' 40) + (Pad '账号 / 密码' 30) + '状态')
    Row '知微' "http://localhost:$(EnvValue ZHIWEI_PORT 8686)" '见上方演示账号' 'zhiwei-nginx' '' ''
    Row 'RabbitMQ 管理台' 'http://127.0.0.1:15672' $rabbit 'zhiwei-rabbitmq' 15672 '-Ports'
    Row 'Nacos 控制台' 'http://127.0.0.1:8848/nacos' '未开启鉴权，直接进入' 'zhiwei-nacos' 8848 '-Ports'
    Row 'MinIO 控制台' 'http://127.0.0.1:9021' $minio 'zhiwei-minio' 9001 '-Ports'
    Row 'Milvus WebUI' 'http://127.0.0.1:9091/webui' '无需登录' 'zhiwei-milvus' 9091 '-Ports'
    Row 'Attu（Milvus）' "http://127.0.0.1:$(EnvValue ATTU_PORT 3001)" '地址已预填，点连接' 'zhiwei-attu' '' '-Tools'
    Row 'SkyWalking' "http://127.0.0.1:$(EnvValue SKYWALKING_UI_PORT 8088)" '无需登录' 'zhiwei-skywalking-ui' '' '-Trace'
    Row 'Prometheus' "http://127.0.0.1:$(EnvValue PROMETHEUS_PORT 9090)" '无需登录' 'zhiwei-prometheus' '' '-Monitor'
    Row 'Grafana' "http://127.0.0.1:$(EnvValue GRAFANA_PORT 3000)" "admin / $(EnvValue GRAFANA_PASSWORD admin)" 'zhiwei-grafana' '' '-Monitor'
    Row 'Swagger 账号' 'http://127.0.0.1:8081/swagger-ui.html' '无需登录' 'zhiwei-user' 8081 '-Ports'
    Row 'Swagger 知识' 'http://127.0.0.1:8082/swagger-ui.html' '无需登录' 'zhiwei-knowledge' 8082 '-Ports'
    Row 'Swagger 对话' 'http://127.0.0.1:8083/swagger-ui.html' '无需登录' 'zhiwei-chat' 8083 '-Ports'
    Row 'Swagger 运营' 'http://127.0.0.1:8085/swagger-ui.html' '无需登录' 'zhiwei-admin' 8085 '-Ports'
    Row 'AI 服务接口文档' 'http://127.0.0.1:8000/docs' '无需登录' 'zhiwei-ai' 8000 '-Ports'
    if (($running -contains 'zhiwei-skywalking-ui') -and ($running -contains 'zhiwei-chat')) {
        $envs = docker inspect zhiwei-chat --format '{{range .Config.Env}}{{println .}}{{end}}'
        if (-not ($envs | Where-Object { $_ -match '^SW_AGENT_COLLECTOR_BACKEND_SERVICES=.+' })) {
            Write-Host ' 注意：SkyWalking 已启动，但 Java 服务没有挂 agent，页面会显示 No Data。用 .\start.ps1 -Trace 重新启动。' -ForegroundColor Red
        }
    }
    Write-Host ' Elasticsearch 没有自带界面，-Ports 时可用 http://127.0.0.1:9200/_cat/indices?v 查看索引；'
    Write-Host ' MySQL（127.0.0.1:3307）、Redis（127.0.0.1:6379）用 DBeaver / Navicat / Another Redis Desktop Manager 等客户端连接。'
}

switch ($Command) {
    'stop' { Compose @allProfiles down; Ok '已停止，数据保留。重新启动：.\start.ps1'; exit 0 }
    'status' { Compose @allProfiles ps; exit 0 }
    'ui' { PrintUi; exit 0 }
    'logs' { if ($Service) { Compose logs -f --tail 200 $Service } else { Compose logs -f --tail 200 }; exit 0 }
    'reset' {
        $answer = Read-Host '将删除全部数据（数据库、文件、索引），不可恢复。输入 yes 确认'
        if ($answer -ne 'yes') { Write-Host '已取消'; exit 1 }
        Compose @allProfiles down -v; Ok '已删除全部数据。重新部署：.\start.ps1'; exit 0
    }
}

# ------------------------------------------------------------------ 内存
$memBytes = [int64](docker info --format '{{.MemTotal}}' 2>$null)
$memGb = [math]::Floor($memBytes / 1GB)
if (-not $Dev -and $memGb -gt 0 -and $memGb -lt 8) {
    Fail "Docker 可用内存只有 ${memGb}GB，完整部署至少需要 8GB（推荐 12GB）。Docker Desktop：Settings → Resources 调大，WSL2 后端编辑 %UserProfile%\.wslconfig 的 memory。"
}

# ------------------------------------------------------------------ 首次运行：生成 .env
function RandomString([int]$length) {
    $chars = [char[]]'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789'
    $bytes = New-Object byte[] $length
    [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($bytes)
    -join ($bytes | ForEach-Object { $chars[$_ % $chars.Length] })
}
if (-not (Test-Path .env)) {
    Step '首次运行：生成 .env（随机密钥）'
    $lines = Get-Content .env.example -Encoding UTF8
    # 开发模式：宿主机上的服务按 application.yml 的默认密码连接中间件，保留 .env.example 的默认值（端口只绑 127.0.0.1）
    $secrets = @{}
    if (-not $Dev) {
        $secrets = @{
            JWT_SECRET = RandomString 48; INTERNAL_TOKEN = RandomString 32; MYSQL_PASSWORD = RandomString 20
            REDIS_PASSWORD = RandomString 20; RABBITMQ_PASSWORD = RandomString 20; MINIO_SECRET_KEY = RandomString 24
            GRAFANA_PASSWORD = RandomString 16
        }
    }
    $lines = $lines | ForEach-Object {
        $line = $_
        foreach ($key in $secrets.Keys) { if ($line -match "^$key=") { $line = "$key=$($secrets[$key])" } }
        $line
    }
    # 不带 BOM 的 UTF-8：docker compose 读取 .env 时不认 BOM
    [System.IO.File]::WriteAllLines((Join-Path $PWD '.env'), $lines, (New-Object System.Text.UTF8Encoding $false))
    if ($Dev) { Ok '已生成 .env（开发模式沿用默认密码，与各服务的本地默认配置一致）。' }
    else { Ok '已生成 .env：数据库、缓存、消息队列、对象存储的密码与签名密钥都是随机的。' }
}
$envText = Get-Content .env -Raw -Encoding UTF8
if ($Cn -and $envText -notmatch '(?m)^MAVEN_MIRROR=') {
    Add-Content .env -Encoding UTF8 -Value "MAVEN_MIRROR=https://maven.aliyun.com/repository/public`nNPM_REGISTRY=https://registry.npmmirror.com`nPIP_INDEX_URL=https://mirrors.aliyun.com/pypi/simple/"
}
$port = '8686'; $adminPassword = 'Admin@123456'; $mysqlPassword = 'zhiwei123'
foreach ($line in Get-Content .env -Encoding UTF8) {
    if ($line -match '^ZHIWEI_PORT=(.+)$') { $port = $Matches[1].Trim() }
    if ($line -match '^MYSQL_PASSWORD=(.+)$') { $mysqlPassword = $Matches[1].Trim() }
    if ($line -match '^ADMIN_PASSWORD=(.+)$') { $adminPassword = $Matches[1].Trim() }
}

# ------------------------------------------------------------------ 启动
if ($Dev) {
    Step '启动基础设施（开发模式）'
    Compose up -d --wait
    Ok '基础设施已就绪。按 docs/development.md 在宿主机启动 Java、Python 与前端。'
    if ($mysqlPassword -ne 'zhiwei123') {
        Write-Host '注意：.env 里的中间件密码不是默认值，宿主机上的服务启动前要设置同名环境变量（MYSQL_PASSWORD、REDIS_PASSWORD、RABBITMQ_PASSWORD、MINIO_SECRET_KEY）。' -ForegroundColor Yellow
    }
    exit 0
}
if ($Pull) {
    Step '拉取预构建镜像'; Compose pull
    Step '启动全部服务（首次约 2~3 分钟）'; Compose @profiles up -d --wait --no-build
} else {
    Step '构建并启动全部服务（首次需要拉取镜像并编译，约 10~15 分钟）'
    Compose @profiles up -d --build --wait
}

if (-not $NoDemo) {
    Step '生成演示数据（经公开接口模拟一家企业的日常使用，首次约 7 分钟；已有数据时跳过）'
    Compose --profile demo run --rm seed
}

Write-Host ''
Ok '=================================================================='
Ok " 知微已启动：http://localhost:$port"
Ok '=================================================================='
Write-Host " 平台超管      企业编码 zhiwei   用户名 admin    密码 $adminPassword"
if (-not $NoDemo) {
    Write-Host ' 演示员工      企业编码 yunfan   用户名 li_na    密码 Demo@123456'
    Write-Host ' 演示管理员    企业编码 yunfan   用户名 zhou_my  密码 Demo@123456'
    Write-Host ' 全部演示账号与演示路线：docs\demo-data.md'
}
Write-Host ''
Write-Host ' 没有配置大模型时以离线模式运行（抽取式回答）。接入模型：在 .env 中填写 LLM_BASE_URL / LLM_API_KEY 后重新执行 .\start.ps1'
Write-Host ' 停止：.\start.ps1 stop    日志：.\start.ps1 logs [服务名]    清空数据：.\start.ps1 reset'
if ($Ports -or $profiles.Count -gt 0) { PrintUi }
else { Write-Host ' 运维界面（RabbitMQ、Nacos、MinIO、SkyWalking、Grafana、Attu、Swagger）：.\start.ps1 -Ops 全部打开，.\start.ps1 ui 查看地址与账号' }
Start-Process "http://localhost:$port"
