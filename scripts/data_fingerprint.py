"""数据指纹：各存储里的数据量与校验和，用于对比容器重建 / 备份恢复前后是否一致。"""
import json
import subprocess
import sys
import urllib.request
from _secrets import mysql_cmd, redis_cmd  # noqa: E402

TABLES = ["sys_tenant", "sys_user", "sys_dept", "sys_role", "sys_menu", "sys_user_role", "sys_role_menu",
          "knowledge_base", "kb_document", "kb_revision_task", "kb_gap_question", "chat_conversation", "chat_message",
          "chat_feedback", "chat_usage_daily", "user_quota", "sys_dept_usage", "sys_tenant_usage",
          "sys_quota_settlement", "sys_operation_log", "sys_notification", "sys_outbox_message", "agent_config"]


def sh(*args):
    return subprocess.run(args, capture_output=True, text=True, encoding="utf-8").stdout.strip()


def mysql(statement, container="zhiwei-mysql"):
    return sh(*mysql_cmd(container, interactive=False), "-N", "zhiwei_agent", "-e", statement)


def fingerprint(container="zhiwei-mysql", only_mysql=False):
    fp = {}
    for t in TABLES:
        # 行数 + 主键校验和：数量一样但内容被替换也能发现
        fp[f"mysql.{t}"] = mysql(f"SELECT CONCAT(COUNT(*), ':', COALESCE(SUM(CRC32(CONCAT_WS('|', "
                                 f"{'message_id' if t == 'sys_quota_settlement' else ('tenant_id, period' if t == 'sys_tenant_usage' else ('dept_id, period' if t == 'sys_dept_usage' else ('user_id, role_id' if t == 'sys_user_role' else ('role_id, menu_id' if t == 'sys_role_menu' else 'id'))))})) ), 0)) FROM {t}",
                                 container)
    if only_mysql:
        return fp
    # MinIO 镜像里没有 find：用一次性 alpine 容器只读挂载数据卷统计对象（每个对象一个 xl.meta）
    fp["minio.objects"] = sh("docker", "run", "--rm", "-v", "zhiwei_minio-data:/data:ro", "alpine:3.20", "sh", "-c",
                             "find /data -name xl.meta | grep -v /.minio.sys/ | wc -l")
    fp["redis.keys"] = sh(*redis_cmd(), "dbsize")
    fp["rabbitmq.queues"] = str(len([l for l in sh("docker", "exec", "zhiwei-rabbitmq", "rabbitmqctl", "-q", "list_queues", "name").splitlines() if l.startswith("agent.")]))
    try:
        es = json.loads(urllib.request.urlopen("http://127.0.0.1:9200/kb_document/_count", timeout=10).read())
        fp["es.documents"] = str(es.get("count"))
    except Exception as e:  # noqa: BLE001
        fp["es.documents"] = f"error {e}"
    # 在 ai 容器里执行（镜像自带 pymilvus），宿主机不需要安装 Python 依赖
    milvus = sh("docker", "exec", "zhiwei-ai", "python", "-c",
                "from pymilvus import MilvusClient\n"
                "c = MilvusClient('http://milvus:19530')\n"
                "print(sum(c.query(n, filter='', output_fields=['count(*)'])[0]['count(*)'] for n in c.list_collections() if n.startswith('zw_chunks_')))")
    fp["milvus.chunks"] = milvus
    return fp


if __name__ == "__main__":
    out = sys.argv[1] if len(sys.argv) > 1 else None
    fp = fingerprint()
    text = json.dumps(fp, ensure_ascii=False, indent=1)
    if out:
        open(out, "w", encoding="utf-8").write(text)
    print(text)
