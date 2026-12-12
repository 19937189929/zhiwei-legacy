"""生成 Grafana 看板 grafana/dashboards/zhiwei-overview.json。

看板 JSON 冗长且面板结构高度重复，手写容易出错；改面板时改这里再运行一次：
    python deploy/monitoring/build_dashboard.py
"""
from __future__ import annotations

import json
from pathlib import Path

DS = {"type": "prometheus", "uid": "zhiwei-prometheus"}
OUT = Path(__file__).parent / "grafana" / "dashboards" / "zhiwei-overview.json"

panels: list[dict] = []
_id = 0
_y = 0


def _next_id() -> int:
    global _id
    _id += 1
    return _id


def row(title: str) -> None:
    global _y
    panels.append({"type": "row", "id": _next_id(), "title": title, "collapsed": False,
                   "gridPos": {"x": 0, "y": _y, "w": 24, "h": 1}})
    _y += 1


def stat(title: str, expr: str, x: int, w: int = 6, unit: str = "short", thresholds: list | None = None,
         description: str = "") -> None:
    panels.append({
        "type": "stat", "id": _next_id(), "title": title, "description": description, "datasource": DS,
        "gridPos": {"x": x, "y": _y, "w": w, "h": 4},
        "targets": [{"refId": "A", "expr": expr, "datasource": DS}],
        "fieldConfig": {"defaults": {"unit": unit, "thresholds": {"mode": "absolute", "steps": thresholds or [
            {"color": "green", "value": None}]}}, "overrides": []},
        "options": {"reduceOptions": {"calcs": ["lastNotNull"]}, "colorMode": "background", "graphMode": "area"},
    })


def series(title: str, targets: list[tuple[str, str]], x: int, w: int = 12, unit: str = "short",
           description: str = "", stack: bool = False) -> None:
    panels.append({
        "type": "timeseries", "id": _next_id(), "title": title, "description": description, "datasource": DS,
        "gridPos": {"x": x, "y": _y, "w": w, "h": 8},
        "targets": [{"refId": chr(65 + i), "expr": expr, "legendFormat": legend, "datasource": DS}
                    for i, (expr, legend) in enumerate(targets)],
        "fieldConfig": {"defaults": {"unit": unit, "custom": {
            "lineWidth": 2, "fillOpacity": 12, "showPoints": "never",
            "stacking": {"mode": "normal" if stack else "none"}}}, "overrides": []},
        "options": {"legend": {"displayMode": "list", "placement": "bottom"}, "tooltip": {"mode": "multi"}},
    })


def advance(height: int) -> None:
    global _y
    _y += height


APP = 'application=~"$application"'

row("总览")
stat("在线实例", 'sum(up)', 0, description="能抓到指标的实例数（Java 5 个 + AI 1 个 + RabbitMQ + Milvus + Prometheus）")
stat("接口 QPS", f'sum(rate(http_server_requests_seconds_count{{{APP}}}[1m]))', 6, unit="reqps")
# 没有任何 5xx 时分子没有时间序列，整个表达式为空；or vector(0) 让它显示 0 而不是"无数据"
stat("5xx 比例", f'(sum(rate(http_server_requests_seconds_count{{{APP},status=~"5.."}}[5m])) '
                f'/ clamp_min(sum(rate(http_server_requests_seconds_count{{{APP}}}[5m])), 1e-9)) or vector(0)', 12,
     unit="percentunit", thresholds=[{"color": "green", "value": None}, {"color": "orange", "value": 0.01},
                                     {"color": "red", "value": 0.05}])
stat("打开的熔断器", 'sum(resilience4j_circuitbreaker_state{state="open"}) or vector(0)', 18,
     thresholds=[{"color": "green", "value": None}, {"color": "red", "value": 1}])
advance(4)

row("接口")
series("各服务 QPS", [(f'sum by (application) (rate(http_server_requests_seconds_count{{{APP}}}[1m]))',
                     "{{application}}")], 0, unit="reqps")
series("接口 P95 耗时（不含流式对话）",
       [(f'histogram_quantile(0.95, sum by (application, le) (rate(http_server_requests_seconds_bucket'
         f'{{{APP},uri!~".*/stream|/actuator.*"}}[5m])))', "{{application}}")], 12, unit="s")
advance(8)
series("最慢的接口（P95）",
       [(f'topk(8, histogram_quantile(0.95, sum by (application, uri, le) (rate(http_server_requests_seconds_bucket'
         f'{{{APP},uri!~".*/stream|/actuator.*"}}[5m]))))', "{{application}} {{uri}}")], 0, unit="s")
series("4xx / 5xx", [(f'sum by (application, status) (rate(http_server_requests_seconds_count'
                      f'{{{APP},status=~"[45].."}}[5m]))', "{{application}} {{status}}")], 12, unit="reqps")
advance(8)

row("问答链路（AI 服务）")
series("检索 / 重排耗时 P95", [
    ('histogram_quantile(0.95, sum by (le) (rate(zhiwei_ai_retrieval_seconds_bucket[5m])))', "检索（含重排）"),
    ('histogram_quantile(0.95, sum by (reranker, le) (rate(zhiwei_ai_rerank_seconds_bucket[5m])))', "重排 {{reranker}}"),
], 0, w=8, unit="s")
series("回答耗时 P50 / P95", [
    ('histogram_quantile(0.5, sum by (le) (rate(zhiwei_ai_answer_seconds_bucket[5m])))', "P50"),
    ('histogram_quantile(0.95, sum by (le) (rate(zhiwei_ai_answer_seconds_bucket[5m])))', "P95"),
], 8, w=8, unit="s")
series("Token 消耗速率", [('sum by (direction) (rate(zhiwei_ai_tokens_total[5m])) * 60', "{{direction}} / 分钟")],
       16, w=8, stack=True)
advance(8)
series("工具调用", [('sum by (tool, outcome) (rate(zhiwei_ai_tool_calls_total[5m])) * 60', "{{tool}} {{outcome}}")],
       0, w=8, description="每分钟调用次数，outcome = ok / error / timeout")
series("检索零命中", [('rate(zhiwei_ai_retrieval_empty_total[5m]) * 60', "零命中 / 分钟")], 8, w=8,
       description="知识库里没有相关资料的问题，持续升高说明有知识缺口")
series("MCP 请求", [('sum by (outcome) (rate(zhiwei_ai_mcp_requests_total[5m])) * 60', "{{outcome}} / 分钟")],
       16, w=8, description="外部 AI 助手经访问令牌的调用；unauthorized 升高可能是令牌被删除或有人在试令牌")
advance(8)

row("JVM 与连接池（虚拟线程）")
series("堆内存使用率", [(f'sum by (application) (jvm_memory_used_bytes{{{APP},area="heap"}}) '
                       f'/ sum by (application) (jvm_memory_max_bytes{{{APP},area="heap"}})', "{{application}}")],
       0, w=8, unit="percentunit")
series("GC 暂停", [(f'sum by (application) (rate(jvm_gc_pause_seconds_sum{{{APP}}}[5m]))', "{{application}}")],
       8, w=8, unit="s", description="每秒花在 GC 暂停上的时间")
series("平台线程数", [(f'sum by (application) (jvm_threads_live_threads{{{APP}}})', "{{application}}")], 16, w=8,
       description="开启虚拟线程后，请求线程不再计入平台线程，这条线不会随并发上涨")
advance(8)
series("数据库连接池：活跃 / 排队", [
    (f'sum by (application) (hikaricp_connections_active{{{APP}}})', "{{application}} 活跃"),
    (f'sum by (application) (hikaricp_connections_pending{{{APP}}})', "{{application}} 排队"),
], 0, description="虚拟线程下并发由连接池兜底：排队持续大于 0 说明池子偏小或有慢 SQL")
series("业务线程池队列", [(f'sum by (application, name) (executor_queued_tasks{{{APP}}})', "{{application}} {{name}}")],
       12, description="看板聚合、配置推送、对话收尾、发件箱投递等有界线程池的排队任务数")
advance(8)

row("消息队列")
series("队列积压", [('sum by (queue) (rabbitmq_detailed_queue_messages_ready)', "{{queue}}")], 0,
       description="待消费消息数；死信队列（*.dead / *.failed）大于 0 需要人工处理")
series("消费者数", [('sum by (queue) (rabbitmq_detailed_queue_consumers)', "{{queue}}")], 12)
advance(8)

dashboard = {
    "uid": "zhiwei-overview",
    "title": "知微 · 服务总览",
    "tags": ["zhiwei"],
    "timezone": "browser",
    "schemaVersion": 39,
    "version": 1,
    "refresh": "30s",
    "time": {"from": "now-1h", "to": "now"},
    "templating": {"list": [{
        "name": "application", "label": "服务", "type": "query", "datasource": DS,
        "query": {"query": "label_values(jvm_info, application)", "refId": "A"},
        "definition": "label_values(jvm_info, application)",
        "includeAll": True, "multi": True, "allValue": ".*",
        "current": {"selected": True, "text": ["All"], "value": ["$__all"]}, "refresh": 2,
    }]},
    "panels": panels,
}

OUT.parent.mkdir(parents=True, exist_ok=True)
OUT.write_text(json.dumps(dashboard, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
print(f"wrote {OUT} ({len(panels)} panels)")
