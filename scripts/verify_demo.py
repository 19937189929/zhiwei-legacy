#!/usr/bin/env python3
"""演示数据验收：检查 MySQL、Milvus、Elasticsearch、Redis、RabbitMQ 之间的数据是否一致，业务计数是否闭合。

在 scripts/seed_demo.py 之后执行。全部检查通过返回 0，否则列出不一致项并返回失败数。
需要能执行 docker 命令（读数据库、Redis、MQ），以及 pymilvus（ai-service 虚拟环境里有）。

用法：python scripts/verify_demo.py
"""
from __future__ import annotations

import json
import subprocess
import sys

from _secrets import mysql_cmd  # noqa: E402

FAILS: list[str] = []


def check(name: str, ok: bool, detail="") -> None:
    print(("PASS " if ok else "FAIL ") + name + ("" if ok else f"  -> {detail}"))
    if not ok:
        FAILS.append(name)


def sql(statement: str) -> list[list[str]]:
    out = subprocess.run([*mysql_cmd(), "-N",
                          "--default-character-set=utf8mb4", "zhiwei_agent", "-e", statement],
                         capture_output=True, text=True, encoding="utf-8")
    return [line.split("\t") for line in out.stdout.strip().splitlines() if line]


def scalar(statement: str) -> int:
    rows = sql(statement)
    return int(rows[0][0]) if rows and rows[0][0] not in ("", "NULL") else 0


def milvus_documents() -> dict[str, int]:
    code = ("from pymilvus import MilvusClient\n"
            "import json\n"
            "c = MilvusClient('http://milvus:19530')\n"
            "docs = {}\n"
            "for name in c.list_collections():\n"
            "    if not name.startswith('zw_chunks_'): continue\n"
            "    it = c.query_iterator(name, batch_size=1000, filter='chunk_index >= 0', output_fields=['doc_id'])\n"
            "    while True:\n"
            "        batch = it.next()\n"
            "        if not batch: break\n"
            "        for row in batch: docs[row['doc_id']] = docs.get(row['doc_id'], 0) + 1\n"
            "    it.close()\n"
            "print(json.dumps(docs))\n")
    # 在 ai 容器里执行（镜像自带 pymilvus），宿主机不需要安装 Python 依赖
    out = subprocess.run(["docker", "exec", "zhiwei-ai", "python", "-c", code],
                         capture_output=True, text=True, encoding="utf-8")
    return json.loads(out.stdout.strip().splitlines()[-1])


def es_documents() -> set[str]:
    # 经容器网络访问 ES（默认不映射到宿主机）
    out = subprocess.run(["docker", "exec", "zhiwei-knowledge", "curl", "-s",
                          "http://elasticsearch:9200/kb_document/_search?size=1000&_source=false"],
                         capture_output=True, text=True, encoding="utf-8")
    hits = json.loads(out.stdout)["hits"]["hits"]
    return {h["_id"] for h in hits}


def main() -> int:
    print("== 文档：数据库 / 向量库 / 全文索引")
    live = {r[0]: int(r[1]) for r in sql(
        "SELECT id, chunk_count FROM kb_document WHERE deleted = 0 AND status = 'READY'")}
    not_live = {r[0] for r in sql("SELECT id FROM kb_document WHERE deleted = 1 OR status <> 'READY'")}
    vectors = milvus_documents()
    check("每篇可检索文档在向量库里都有切块，且切块数与数据库一致",
          all(vectors.get(d) == n for d, n in live.items()),
          {d: (n, vectors.get(d)) for d, n in live.items() if vectors.get(d) != n})
    check("向量库里没有已删除 / 已被取代 / 解析失败文档的残留切块", not (set(vectors) & not_live),
          set(vectors) & not_live)
    check("向量库里没有数据库不认识的文档", set(vectors) <= set(live) | not_live, set(vectors) - set(live) - not_live)
    es = es_documents()
    check("全文索引与可检索文档一一对应", es == set(live), (len(es), len(live), list(es ^ set(live))[:5]))

    print("\n== 计数闭合")
    drift = sql("SELECT kb.name, kb.document_count, COUNT(d.id) FROM knowledge_base kb "
                "LEFT JOIN kb_document d ON d.kb_id = kb.id AND d.deleted = 0 AND d.status <> 'SUPERSEDED' "
                "WHERE kb.deleted = 0 GROUP BY kb.id HAVING kb.document_count <> COUNT(d.id)")
    check("知识库文档数 = 实际未删除、未被取代的文档数", not drift, drift)
    drift = sql("SELECT c.id, c.message_count, COUNT(m.id) FROM chat_conversation c "
                "LEFT JOIN chat_message m ON m.conversation_id = c.id AND m.deleted = 0 "
                "WHERE c.deleted = 0 GROUP BY c.id HAVING c.message_count <> COUNT(m.id)")
    check("会话消息数 = 实际消息条数", not drift, drift[:5])
    check("没有停在\"生成中\"的回答", scalar("SELECT COUNT(*) FROM chat_message WHERE status = 'STREAMING'") == 0)
    drift = sql("SELECT u.username, q.used_tokens, COALESCE(s.total, 0) FROM user_quota q "
                "JOIN sys_user u ON u.id = q.user_id "
                "LEFT JOIN (SELECT user_id, SUM(tokens) total FROM sys_quota_settlement "
                "           WHERE period = DATE_FORMAT(NOW(), '%Y-%m') GROUP BY user_id) s ON s.user_id = q.user_id "
                "WHERE q.period = DATE_FORMAT(NOW(), '%Y-%m') AND q.used_tokens <> COALESCE(s.total, 0)")
    check("个人本月已用额度 = 本月结算记录之和（每条回答恰好记账一次）", not drift, drift)
    drift = sql("SELECT t.code, COALESCE(u.used_tokens, 0), COALESCE(s.total, 0) FROM sys_tenant t "
                "LEFT JOIN sys_tenant_usage u ON u.tenant_id = t.id AND u.period = DATE_FORMAT(NOW(), '%Y-%m') "
                "LEFT JOIN (SELECT tenant_id, SUM(tokens) total FROM sys_quota_settlement "
                "           WHERE period = DATE_FORMAT(NOW(), '%Y-%m') GROUP BY tenant_id) s ON s.tenant_id = t.id "
                "WHERE COALESCE(u.used_tokens, 0) <> COALESCE(s.total, 0)")
    check("企业本月用量 = 本月结算记录之和", not drift, drift)
    drift = sql("SELECT d.user_id, d.tokens, COALESCE(SUM(m.tokens_in + m.tokens_out), 0) FROM "
                "(SELECT user_id, SUM(tokens_in + tokens_out) tokens FROM chat_usage_daily GROUP BY user_id) d "
                "LEFT JOIN chat_message m ON m.user_id = d.user_id AND m.role = 'ASSISTANT' AND m.status = 'DONE' "
                "GROUP BY d.user_id, d.tokens HAVING d.tokens <> COALESCE(SUM(m.tokens_in + m.tokens_out), 0)")
    check("用量统计 = 成功回答的 Token 之和（失败的回答不计费）", not drift, drift)
    drift = sql("SELECT u.username, q.used_storage_bytes, COALESCE(SUM(d.file_size), 0) FROM user_quota q "
                "JOIN sys_user u ON u.id = q.user_id "
                "LEFT JOIN kb_document d ON d.owner_id = q.user_id AND d.deleted = 0 "
                "GROUP BY q.user_id, u.username, q.used_storage_bytes "
                "HAVING q.used_storage_bytes <> COALESCE(SUM(d.file_size), 0)")
    check("个人已用存储 = 名下未删除文档的文件大小之和", not drift, drift)

    print("\n== 消息与事件")
    check("事务消息表没有积压或投递失败",
          scalar("SELECT COUNT(*) FROM sys_outbox_message WHERE status <> 'SENT'") == 0,
          sql("SELECT status, COUNT(*) FROM sys_outbox_message GROUP BY status"))
    # 在 RabbitMQ 容器里查询，不依赖管理端口是否映射到宿主机
    out = subprocess.run(["docker", "exec", "zhiwei-rabbitmq", "rabbitmqctl", "-q", "list_queues", "name", "messages"],
                         capture_output=True, text=True, encoding="utf-8")
    queues = {parts[0]: int(parts[1]) for parts in (line.split() for line in out.stdout.splitlines())
              if len(parts) == 2 and parts[1].isdigit()}
    check("业务队列全部消费完", all(v == 0 for k, v in queues.items() if k not in ("agent.ingest.dead",)), queues)
    failed = scalar("SELECT COUNT(*) FROM kb_document WHERE status = 'FAILED' AND deleted = 0")
    check("死信队列里只有预期的解析失败（需要密码的 PDF、空白文件）",
          queues.get("agent.ingest.dead", 0) <= failed, (queues.get("agent.ingest.dead"), failed))

    print("\n== 业务场景覆盖")
    expect = {
        "企业（含到期 / 停用）": ("SELECT COUNT(*) FROM sys_tenant WHERE code <> 'zhiwei'", 4),
        "停用的企业": ("SELECT COUNT(*) FROM sys_tenant WHERE status = 0 OR expire_at < NOW()", 2),
        "员工账号": ("SELECT COUNT(*) FROM sys_user WHERE tenant_id <> 1", 30),
        "停用账号": ("SELECT COUNT(*) FROM sys_user WHERE status = 0", 1),
        "自定义角色": ("SELECT COUNT(*) FROM sys_role WHERE built_in = 0", 3),
        "三种可见范围的知识库": ("SELECT COUNT(DISTINCT visibility) FROM knowledge_base WHERE deleted = 0", 3),
        "可检索文档": ("SELECT COUNT(*) FROM kb_document WHERE status = 'READY' AND deleted = 0", 40),
        "机密文档": ("SELECT COUNT(*) FROM kb_document WHERE security_level = 3 AND deleted = 0", 5),
        "已被新版本取代的历史版本": ("SELECT COUNT(*) FROM kb_document WHERE status = 'SUPERSEDED'", 2),
        "解析失败的文档（需要密码的 PDF、空白文件）": ("SELECT COUNT(*) FROM kb_document WHERE status = 'FAILED'", 2),
        "DOCX / PDF / TXT 文档": ("SELECT COUNT(DISTINCT file_type) FROM kb_document", 4),
        "已过期 / 即将过期的文档": ("SELECT COUNT(*) FROM kb_document WHERE expire_at IS NOT NULL", 2),
        "多轮会话": ("SELECT COUNT(*) FROM chat_conversation WHERE message_count >= 4", 10),
        "带引用的回答": ("SELECT COUNT(*) FROM chat_message WHERE role = 'ASSISTANT' AND citations IS NOT NULL", 30),
        "点赞与点踩": ("SELECT COUNT(DISTINCT rating) FROM chat_feedback", 2),
        "知识缺口": ("SELECT COUNT(*) FROM kb_gap_question", 3),
        "修订任务（多种来源与状态）": ("SELECT COUNT(DISTINCT CONCAT(reason, status)) FROM kb_revision_task", 3),
        "登录失败记录": ("SELECT COUNT(*) FROM sys_audit_login WHERE success = 0", 5),
        "部门额度": ("SELECT COUNT(*) FROM sys_dept_quota", 4),
        "设置了企业总额度的企业": ("SELECT COUNT(*) FROM sys_tenant WHERE monthly_token_pool IS NOT NULL", 1),
        "企业自己的 Agent 配置": ("SELECT COUNT(DISTINCT tenant_id) FROM agent_config WHERE tenant_id <> 1", 1),
        "站内通知": ("SELECT COUNT(*) FROM sys_notification", 10),
        "审计日志": ("SELECT COUNT(*) FROM sys_operation_log", 20),
    }
    for name, (statement, minimum) in expect.items():
        value = scalar(statement)
        check(f"{name}：{value}（至少 {minimum}）", value >= minimum, value)

    print(f"\n{len(FAILS)} failed")
    return len(FAILS)


if __name__ == "__main__":
    sys.exit(main())
