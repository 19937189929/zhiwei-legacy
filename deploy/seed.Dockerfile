# 演示数据镜像：在 AI 服务镜像的基础上加入演示脚本与语料（约 2MB）。
# 一键部署时 compose 直接挂载 scripts/ 与 deploy/demo/，用不到这个镜像；
# Kubernetes 没有宿主机目录可挂，Helm 的演示数据 Job（demo.enabled=true）用它。
#
#   docker build -f deploy/seed.Dockerfile --build-arg AI_IMAGE=zhiwei/ai:1.0.0 -t zhiwei/seed:1.0.0 .
ARG AI_IMAGE=zhiwei/ai:1.0.0
FROM ${AI_IMAGE}
WORKDIR /work
COPY --chown=zhiwei:zhiwei scripts/seed_demo.py scripts/
COPY --chown=zhiwei:zhiwei deploy/demo deploy/demo
ENTRYPOINT ["python", "-u", "scripts/seed_demo.py"]
