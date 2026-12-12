# syntax=docker/dockerfile:1.7
#
# Python AI 服务镜像（解析、检索、Agent）。在 ai-service 目录构建：
#
#   docker build -t zhiwei/ai:1.0.0 ai-service
#
# 关键环境变量（完整列表见 app/core/config.py，字段名大写即变量名）：
#   MILVUS_URI / RABBITMQ_URL / NACOS_SERVER_ADDR   基础设施地址
#   REGISTER_IP=auto                                注册到 Nacos 的地址取容器 IP，Java 据此回连
#   OCR_ENABLED / OCR_MAX_PAGES                      扫描件文字识别开关与页数上限

FROM python:3.12-slim

ENV PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    PYTHONDONTWRITEBYTECODE=1 \
    TZ=Asia/Shanghai \
    DATA_DIR=/app/data

WORKDIR /app

# 国内网络可传 --build-arg PIP_INDEX_URL=https://mirrors.aliyun.com/pypi/simple/
ARG PIP_INDEX_URL=https://pypi.org/simple
# OCR 依赖的 OpenCV 需要 libGL / libglib（slim 镜像里没有）
RUN apt-get update && apt-get install -y --no-install-recommends libgl1 libglib2.0-0 && rm -rf /var/lib/apt/lists/*
COPY requirements.txt requirements-ocr.txt ./
RUN --mount=type=cache,target=/root/.cache/pip pip install --index-url "$PIP_INDEX_URL" -r requirements.txt -r requirements-ocr.txt

COPY app ./app

# 非 root 运行；数据目录（运行时配置副本、本地索引兜底）交给这个用户
RUN groupadd --system --gid 10001 zhiwei && useradd --system --uid 10001 --gid zhiwei zhiwei \
    && mkdir -p /app/data && chown -R zhiwei:zhiwei /app/data
USER zhiwei

# 运行时配置副本与本地索引落在挂载卷上，重启不丢（向量索引本身在 Milvus）
VOLUME ["/app/data"]

EXPOSE 8000

HEALTHCHECK --interval=15s --timeout=3s --start-period=30s --retries=3 \
    CMD python -c "import urllib.request,sys; sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:8000/health', timeout=2).status == 200 else 1)"

CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000", "--proxy-headers"]
