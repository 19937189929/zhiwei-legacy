# syntax=docker/dockerfile:1.7
#
# Elasticsearch + IK 中文分词插件。在仓库根目录构建：
#
#   docker build -f deploy/elasticsearch.Dockerfile -t zhiwei/elasticsearch:9.2.8-ik .
#
# IK 的版本必须与 ES 完全一致（插件按 ES 版本编译，差一个小版本也装不上），两者用同一个参数 ES_VERSION。
# 不能访问插件下载站时，用 --build-arg IK_URL=file:///tmp/ik.zip 并把 zip 放进构建上下文另行 COPY。
ARG ES_VERSION=9.2.8
FROM docker.elastic.co/elasticsearch/elasticsearch:${ES_VERSION}
ARG ES_VERSION
ARG IK_URL=https://release.infinilabs.com/analysis-ik/stable/elasticsearch-analysis-ik-${ES_VERSION}.zip

# --batch：插件申请的额外权限自动确认（IK 要读写自己的词典目录）
RUN bin/elasticsearch-plugin install --batch "${IK_URL}"
