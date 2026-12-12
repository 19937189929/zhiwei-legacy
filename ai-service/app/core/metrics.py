"""Prometheus 指标：AI 服务自己的业务指标，``/metrics`` 暴露给 Prometheus 抓取。

Java 服务的 JVM、HTTP、连接池、熔断器指标由 Micrometer 自动产出（``/actuator/prometheus``）；
这里补的是 Java 看不到的那一段——检索、重排、工具调用、模型调用、MCP——对应 Grafana 的"问答链路"面板。

命名遵循 Prometheus 约定：``zhiwei_ai_`` 前缀、时长用秒、计数器以 ``_total`` 结尾；
标签只用取值有限的字段（工具名、结果），不放用户 ID、知识库 ID 这类无限基数的值。
"""
from __future__ import annotations

from prometheus_client import Counter, Histogram

#: 时长分桶（秒）：检索通常几十毫秒，模型首字与整段回答可能到几十秒
_LATENCY_BUCKETS = (0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60)

RETRIEVAL_SECONDS = Histogram(
    "zhiwei_ai_retrieval_seconds", "一次知识库检索（召回 + 融合 + 重排）的耗时", buckets=_LATENCY_BUCKETS)
RETRIEVAL_EMPTY = Counter(
    "zhiwei_ai_retrieval_empty_total", "检索没有命中任何切块的次数（知识缺口的先行指标）")
RERANK_SECONDS = Histogram(
    "zhiwei_ai_rerank_seconds", "重排耗时", ["reranker"], buckets=_LATENCY_BUCKETS)
RERANK_FALLBACK = Counter(
    "zhiwei_ai_rerank_fallback_total", "远程重排失败、退回本地重排的次数")
TOOL_CALLS = Counter(
    "zhiwei_ai_tool_calls_total", "Agent 工具调用次数", ["tool", "outcome"])
LLM_SECONDS = Histogram(
    "zhiwei_ai_answer_seconds", "一次回答从开始到结束的耗时", ["mode"], buckets=_LATENCY_BUCKETS)
LLM_TOKENS = Counter(
    "zhiwei_ai_tokens_total", "回答消耗的 Token", ["direction"])
MCP_REQUESTS = Counter(
    "zhiwei_ai_mcp_requests_total", "MCP 端点请求数", ["outcome"])
