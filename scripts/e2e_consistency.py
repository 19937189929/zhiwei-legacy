"""一致性加固的运行时验证：真实并发请求、真实消息重投与消费失败、真实 Redis 数据丢失。

覆盖：
  1. 额度结算恰好一次：对话结束后经事务消息表结算；同一条结算消息重复投递不会重复扣
  2. 消费失败不丢：坏消息在本地退避重试后进入消费失败队列，而不是被静默丢弃
  3. 并发上传两个新版本：不会出现两个相同版本号
  4. 并发删除同一文档：知识库文档数不会被扣两次
  5. 布隆过滤器丢失后新建知识库：已有知识库不会被误判为不存在
  6. 连点两次"踩"：只产生一次差评事件
  7. 双击"转任务" / 并发处理任务：只有一个成功
  8. 停用账号与本人改资料并发：账号不会被写回启用
  9. 并发分配部门额度：同级之和不会超过上级
 10. 删除知识库与上传并发：不会留下孤儿文档
 11-13. 解析回调竞态、向量库与全文索引对账、检索库 / 全文索引宕机时删除文档（删除事件重试）

用法：python scripts/e2e_consistency.py（需要全部服务经网关运行）
"""
import base64
import json
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from _secrets import ADMIN_PASSWORD, RABBITMQ_PASSWORD, RABBITMQ_USER, mysql_cmd, redis_cmd  # noqa: E402

GW = "http://127.0.0.1:8090"
MQ = "http://127.0.0.1:15672/api"
MQ_AUTH = "Basic " + base64.b64encode(f"{RABBITMQ_USER}:{RABBITMQ_PASSWORD}".encode()).decode()
FAILS = []


def call(method, path, token=None, body=None):
    req = urllib.request.Request(GW + path, data=json.dumps(body).encode() if body is not None else None, method=method)
    req.add_header("Content-Type", "application/json; charset=utf-8")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status, json.loads(r.read().decode() or "{}")
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode() or "{}")
        except ValueError:
            return e.code, {}


def mq(method, path, body=None):
    req = urllib.request.Request(MQ + path, data=json.dumps(body).encode() if body is not None else None, method=method)
    req.add_header("Content-Type", "application/json")
    req.add_header("Authorization", MQ_AUTH)
    with urllib.request.urlopen(req, timeout=30) as r:
        data = r.read().decode()
        return json.loads(data) if data else {}


def publish(routing_key, payload, message_id):
    """经 RabbitMQ 管理接口向业务交换机投递一条消息（模拟重复投递 / 坏消息）。"""
    return mq("POST", "/exchanges/%2F/agent.direct/publish", {
        "properties": {"content_type": "application/json", "message_id": message_id, "delivery_mode": 2},
        "routing_key": routing_key, "payload": json.dumps(payload), "payload_encoding": "string"})


def upload(token, kb_id, filename, text, **params):
    boundary = uuid.uuid4().hex
    body = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{filename}\"\r\n"
            f"Content-Type: text/markdown\r\n\r\n").encode() + text.encode("utf-8") + f"\r\n--{boundary}--\r\n".encode()
    query = "&".join(f"{k}={v}" for k, v in params.items() if v is not None)
    req = urllib.request.Request(f"{GW}/api/knowledge/bases/{kb_id}/documents" + (f"?{query}" if query else ""),
                                 data=body, method="POST")
    req.add_header("Content-Type", f"multipart/form-data; boundary={boundary}")
    req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status, json.loads(r.read().decode())
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode() or "{}")



def _open_stream(req, attempts=8):
    """发起流式提问。测试流量都来自同一个 IP，会撞上网关按 IP 的对话限流（429）：按 Retry-After 等待后重试，
    和真实客户端的行为一致。额度用完（42901）不是限流，直接抛出。"""
    for attempt in range(attempts):
        try:
            return urllib.request.urlopen(req, timeout=120)
        except urllib.error.HTTPError as e:
            body = e.read().decode("utf-8", "ignore")
            if e.code != 429 or "42901" in body or attempt == attempts - 1:
                raise
            time.sleep(float(e.headers.get("Retry-After") or 3) + 1)

def ask(token, question, conversation_id=None, kb_id=None):
    body = {"question": question, "mode": "QA", "conversationId": conversation_id, "kbId": kb_id}
    req = urllib.request.Request(GW + "/api/chat/stream", data=json.dumps(body).encode(), method="POST")
    req.add_header("Content-Type", "application/json")
    req.add_header("Accept", "text/event-stream")
    req.add_header("Authorization", "Bearer " + token)
    meta, done, event = {}, {}, None
    with _open_stream(req) as r:
        for raw in r:
            line = raw.decode("utf-8").rstrip("\n")
            if line.startswith("event:"):
                event = line[6:].strip()
            elif line.startswith("data:"):
                data = json.loads(line[5:].strip())
                if event == "meta":
                    meta = data
                elif event in ("done", "error"):
                    done = data
                    break
    return meta, done


def sql(statement):
    out = subprocess.run([*mysql_cmd(), "-N",
                          "--default-character-set=utf8mb4", "zhiwei_agent", "-e", statement],
                         capture_output=True, text=True, encoding="utf-8")
    return [line.split("\t") for line in out.stdout.strip().splitlines() if line]


def redis(*args):
    return subprocess.run([*redis_cmd(), *args],
                          capture_output=True, text=True).stdout.strip()


def check(name, cond, detail=""):
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else f"  -> {detail}"))
    if not cond:
        FAILS.append(name)


def login(t, u, p="Demo@123456"):
    st, res = call("POST", "/api/auth/login", body={"tenantCode": t, "username": u, "password": p})
    assert st == 200, (u, st, res)
    return res["data"]["accessToken"]


def wait(predicate, timeout=30, interval=1):
    end = time.time() + timeout
    while time.time() < end:
        value = predicate()
        if value:
            return value
        time.sleep(interval)
    return None


def race(*calls):
    """同时发出多个请求（Barrier 对齐起跑），返回各自的结果。"""
    barrier = threading.Barrier(len(calls))
    results = [None] * len(calls)

    def run(i, fn):
        barrier.wait()
        results[i] = fn()

    threads = [threading.Thread(target=run, args=(i, fn)) for i, fn in enumerate(calls)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    return results


def wait_ready(token, kb_id, doc_id, timeout=90):
    def ready():
        st, res = call("GET", f"/api/knowledge/documents?kbId={kb_id}&size=50&status=", token)
        for d in (res.get("data") or {}).get("records", []):
            if d["id"] == doc_id and d["status"] in ("READY", "FAILED"):
                return d["status"]
        return None
    return wait(ready, timeout, 2)


def used_tokens(token):
    return call("GET", "/api/quota", token)[1]["data"]["usedTokens"]


def message_tokens(message_id):
    rows = sql(f"SELECT tokens_in + tokens_out FROM chat_message WHERE id = {message_id}")
    return int(rows[0][0]) if rows else 0


def failed_queue_messages():
    return mq("GET", "/queues/%2F/agent.consumer.failed").get("messages", 0)



AI = "http://127.0.0.1:8000"
KNOWLEDGE = "http://127.0.0.1:8082"
INTERNAL = {"X-Internal-Token": "zhiwei-internal-dev-token", "Content-Type": "application/json"}


def raw(method, url, body=None, headers=None):
    req = urllib.request.Request(url, data=json.dumps(body).encode() if body is not None else None, method=method)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status, json.loads(r.read().decode() or "{}")
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode() or "{}")
        except ValueError:
            return e.code, {}


def milvus_docs(doc_ids):
    """检索库里这些文档还剩多少切块。"""
    code = ("from pymilvus import MilvusClient\n"
            "c = MilvusClient('http://milvus:19530')\n"
            f"ids = {list(map(str, doc_ids))!r}\n"
            "expr = 'doc_id in [' + ','.join('\"%s\"' % i for i in ids) + ']'\n"
            "print(sum(c.query(n, filter=expr, output_fields=['count(*)'])[0]['count(*)'] for n in c.list_collections() if n.startswith('zw_chunks_')))")
    # 在 ai 容器里执行（镜像自带 pymilvus），宿主机不需要安装 Python 依赖
    out = subprocess.run(["docker", "exec", "zhiwei-ai", "python", "-c", code],
                         capture_output=True, text=True).stdout.strip()
    return int(out or "0")


def docker(*args):
    return subprocess.run(["docker", *args], capture_output=True, text=True).returncode == 0


def es_has(doc_id):
    """全文索引里是否还有这篇文档（经容器网络访问 ES，默认不映射到宿主机）。ES 不可用时返回 None。"""
    out = subprocess.run(["docker", "exec", "zhiwei-knowledge", "curl", "-s", "-o", "/dev/null", "-w", "%{http_code}",
                          f"http://elasticsearch:9200/kb_document/_doc/{doc_id}"], capture_output=True, text=True)
    code = out.stdout.strip()
    return True if code == "200" else False if code == "404" else None


def healthy(container, timeout=180):
    return wait(lambda: subprocess.run(["docker", "inspect", "-f", "{{.State.Health.Status}}", container],
                                       capture_output=True, text=True).stdout.strip() == "healthy", timeout, 3)

if __name__ == "__main__":
    stamp = str(int(time.time()))[-5:]
    admin, kbo, alice, lead = (login("acme", "acme_admin"), login("acme", "kb_owner"), login("acme", "alice"),
                               login("acme", "dev_lead"))

    # ================================================== 1. 额度结算恰好一次
    before = used_tokens(alice)
    meta, done = ask(alice, f"用一句话介绍一下你自己（{stamp}）")
    message_id = done.get("messageId") or meta.get("messageId")
    tokens = message_tokens(message_id)
    settled = wait(lambda: sql(f"SELECT tokens FROM sys_quota_settlement WHERE message_id = {message_id}"), 20)
    check("对话结束后经事务消息表结算，写入结算记录", settled and int(settled[0][0]) == tokens, (settled, tokens))
    after = wait(lambda: (lambda v: v if v >= before + tokens else None)(used_tokens(alice)), 10)
    check("个人用量按实际 Token 增加", after == before + tokens, (before, after, tokens))
    tenant_id = sql("SELECT id FROM sys_tenant WHERE code = 'acme'")[0][0]
    user_id = sql("SELECT id FROM sys_user WHERE username = 'alice' AND tenant_id = " + tenant_id)[0][0]
    duplicate = {"tenantId": int(tenant_id), "userId": user_id, "reservationId": None, "messageId": str(message_id),
                 "tokens": tokens, "occurredAt": int(time.time() * 1000)}
    publish("quota.settle", duplicate, f"dup-{stamp}-1")
    publish("quota.settle", duplicate, f"dup-{stamp}-2")
    time.sleep(4)
    check("同一条回答的结算消息重复投递两次，用量不变（结算记录主键去重）", used_tokens(alice) == after,
          (after, used_tokens(alice)))

    # ================================================== 2. 消费失败进入失败队列
    failed_before = failed_queue_messages()
    publish("quota.settle", {"tenantId": int(tenant_id), "userId": "not-a-number", "messageId": f"bad{stamp}",
                             "tokens": 1, "occurredAt": 0}, f"bad-{stamp}")
    arrived = wait(lambda: failed_queue_messages() > failed_before, 40, 2)
    check("坏消息退避重试 4 次后进入消费失败队列（不再静默丢弃）", arrived, failed_queue_messages())
    if arrived:
        got = mq("POST", "/queues/%2F/agent.consumer.failed/get",
                 {"count": 50, "ackmode": "ack_requeue_false", "encoding": "auto"})
        mine = [m for m in got if f"bad{stamp}" in m.get("payload", "")]
        headers = mine[0]["properties"].get("headers", {}) if mine else {}
        check("失败消息带着异常信息与原路由键", "x-exception-message" in headers
              and headers.get("x-original-routingKey") == "quota.settle", headers.keys())

    # ================================================== 准备一个知识库
    st, res = call("POST", "/api/knowledge/bases", lead, {"name": f"一致性测试{stamp}", "description": "e2e", "visibility": "DEPT"})
    kb = res["data"]["id"]
    st, res = upload(lead, kb, f"发布规范{stamp}.md", "# 发布规范\n\n每周二、周四发布，发布前需要两人评审。回滚需在 10 分钟内完成。")
    doc = res["data"]["id"]
    check("基础文档解析完成", wait_ready(lead, kb, doc) == "READY")

    # ================================================== 3. 并发上传两个新版本
    results = race(lambda: upload(lead, kb, f"发布规范{stamp}-a.md", "# 发布规范 A\n\n每周二发布。", replaceDocumentId=doc),
                   lambda: upload(lead, kb, f"发布规范{stamp}-b.md", "# 发布规范 B\n\n每周四发布。", replaceDocumentId=doc))
    codes = sorted(r[0] for r in results)
    versions = sql(f"SELECT version_no, COUNT(*) FROM kb_document WHERE version_group_id = {doc} GROUP BY version_no")
    check("并发上传两个新版本：没有重复的版本号", all(c == "1" for _, c in versions), versions)
    check("并发上传两个新版本：至少一个成功，失败的给出可读提示", 200 in codes
          and all(r[0] == 200 or "新版本" in r[1].get("message", "") for r in results), results)
    for status, body in results:
        if status == 200:
            wait_ready(lead, kb, body["data"]["id"])

    # ================================================== 4. 并发删除同一文档
    st, res = upload(lead, kb, f"临时{stamp}.md", f"# 临时\n\n用于并发删除测试 {stamp}。")
    tmp = res["data"]["id"]
    wait_ready(lead, kb, tmp)
    race(lambda: call("DELETE", f"/api/knowledge/documents/{tmp}", lead),
         lambda: call("DELETE", f"/api/knowledge/documents/{tmp}", lead))
    count, real = sql(f"SELECT document_count, (SELECT COUNT(*) FROM kb_document WHERE kb_id = {kb} AND deleted = 0 "
                      f"AND status <> 'SUPERSEDED') FROM knowledge_base WHERE id = {kb}")[0]
    check("并发删除同一文档：文档数与真实行数一致（不会扣两次）", count == real, (count, real))

    # ================================================== 5. 布隆过滤器丢失
    platform = login("zhiwei", "admin", ADMIN_PASSWORD)
    other_kb = call("POST", "/api/knowledge/bases", platform, {"name": f"平台库{stamp}", "visibility": "PRIVATE"})[1]["data"]["id"]
    redis("DEL", "zw:bloom:kb-ids", "zw:bloom:doc-ids")
    st, _ = call("GET", f"/api/knowledge/bases/{kb}", lead)
    check("过滤器丢失后已有知识库照常访问（失败开放）", st == 200, st)
    st, res = call("POST", "/api/knowledge/bases", lead, {"name": f"过滤器重建{stamp}", "visibility": "PRIVATE"})
    new_kb = res["data"]["id"]
    rebuilt = wait(lambda: redis("EXISTS", "zw:bloom:kb-ids") == "1", 15)
    check("新建知识库触发后台重建过滤器", rebuilt)
    time.sleep(1)
    st1, _ = call("GET", f"/api/knowledge/bases/{kb}", lead)
    st2, _ = call("GET", f"/api/knowledge/bases/{new_kb}", lead)
    check("重建后已有知识库和新知识库都能访问（不会只剩新 ID 导致大面积 404）", st1 == 200 and st2 == 200, (st1, st2))
    # 重建由 acme 的请求触发：其他租户的知识库也必须在过滤器里（重建查询忽略了租户条件）
    st3, _ = call("GET", f"/api/knowledge/bases/{other_kb}", platform)
    check("由 acme 的请求触发的重建，包含其他租户的知识库", st3 == 200, st3)
    call("DELETE", f"/api/knowledge/bases/{other_kb}", platform)
    call("DELETE", f"/api/knowledge/bases/{new_kb}", lead)

    # ================================================== 6. 连点两次"踩"
    conv = call("POST", "/api/conversations", lead, {"kbId": kb, "title": "一致性"})[1]["data"]["id"]
    meta, done = ask(lead, "多久发布一次？", conversation_id=conv)
    answer = done.get("messageId") or meta.get("messageId")
    race(lambda: call("POST", "/api/feedback", lead, {"messageId": answer, "rating": -1}),
         lambda: call("POST", "/api/feedback", lead, {"messageId": answer, "rating": -1}))
    time.sleep(2)
    negatives = sql(f"SELECT COUNT(*) FROM sys_outbox_message WHERE routing_key = 'knowledge.citation' "
                    f"AND payload LIKE '%{answer}%' AND payload LIKE '%\"NEGATIVE\"%'")[0][0]
    rows = sql(f"SELECT COUNT(*) FROM chat_feedback WHERE message_id = {answer}")[0][0]
    check("连点两次踩：只有一条反馈", rows == "1", rows)
    citations = sql(f"SELECT citations FROM chat_message WHERE id = {answer}")[0][0]
    if citations not in ("NULL", ""):
        check("连点两次踩：只产生一次差评事件", negatives == "1", negatives)

    # ================================================== 7. 双击转任务 / 并发处理任务
    for q in ("公司年会在哪个城市举办？", "请问公司年会在哪个城市举办"):
        ask(alice, q, conversation_id=call("POST", "/api/conversations", alice, {"kbId": kb})[1]["data"]["id"])
    gap = wait(lambda: next((g for g in (call("GET", f"/api/knowledge/gaps?kbId={kb}", admin)[1].get("data") or {})
                             .get("records", []) if "年会" in g["question"]), None), 20)
    if gap:
        r1, r2 = race(lambda: call("POST", f"/api/knowledge/gaps/{gap['id']}/task", admin),
                      lambda: call("POST", f"/api/knowledge/gaps/{gap['id']}/task", admin))
        tasks = sql(f"SELECT COUNT(*) FROM kb_revision_task WHERE gap_id = {gap['id']}")[0][0]
        check("双击转任务：只建出一个任务", tasks == "1" and sorted([r1[0], r2[0]]) == [200, 400], (tasks, r1, r2))
        st, _ = call("PUT", f"/api/knowledge/gaps/{gap['id']}/ignore", admin)
        check("已转任务的缺口不能再被忽略", st == 400, st)
        task_id = sql(f"SELECT id FROM kb_revision_task WHERE gap_id = {gap['id']}")[0][0]
        a, b = race(lambda: call("PUT", f"/api/knowledge/tasks/{task_id}", lead, {"status": "IN_PROGRESS"}),
                    lambda: call("PUT", f"/api/knowledge/tasks/{task_id}", lead, {"status": "CLOSED", "resolution": "无需处理"}))
        final = sql(f"SELECT status FROM kb_revision_task WHERE id = {task_id}")[0][0]
        # 真正并发时只有一个成功；如果两个请求先后提交，"开始处理 -> 关闭"本身是合法流转，两个都会成功。
        # 不变量：结果与成功的请求一致，并且关闭之后不会被重新打开成"处理中"
        if a[0] == 200 and b[0] == 200:
            ok = final == "CLOSED"
        else:
            ok = sorted([a[0], b[0]]) == [200, 400] and final == ("IN_PROGRESS" if a[0] == 200 else "CLOSED")
        check("并发处理同一任务：结果与成功的请求一致，已关闭的任务不会被重新打开", ok, (a[0], b[0], final))
    else:
        check("出现知识缺口", False, "gap not found")

    # ================================================== 8. 停用账号与本人改资料并发
    depts = call("GET", "/api/system/depts", admin)[1]["data"]
    root_dept = depts[0]["id"]
    member_role = next(r["id"] for r in call("GET", "/api/system/roles", admin)[1]["data"] if r["code"] == "MEMBER")
    disabled_ok = True
    for i in range(5):
        name = f"cc{stamp}{i}"
        st, res = call("POST", "/api/system/users", admin, {"username": name, "nickname": name, "password": "Demo@123456",
                                                            "deptId": root_dept, "roleIds": [member_role]})
        uid = res["data"]["id"]
        user_token = login("acme", name)
        race(lambda: call("PUT", f"/api/system/users/{uid}", admin, {"status": 0}),
             lambda: call("PUT", "/api/users/me", user_token, {"nickname": name + "-改"}))
        status = sql(f"SELECT status FROM sys_user WHERE id = {uid}")[0][0]
        disabled_ok = disabled_ok and status == "0"
    check("停用账号与本人改资料并发 ×5：账号始终保持停用（不会被整行写回启用）", disabled_ok)

    # ================================================== 9. 并发分配部门额度
    overview = call("GET", "/api/system/quota/overview", admin)[1]["data"]

    def find(nodes, name):
        for n in nodes:
            if n["name"] == name:
                return n
            hit = find(n.get("children") or [], name)
            if hit:
                return hit
    rd, fe, be = find(overview["depts"], "研发中心"), find(overview["depts"], "前端组"), find(overview["depts"], "后端组")
    call("PUT", f"/api/system/quota/depts/{rd['id']}", admin, {"monthlyLimit": 1_000_000})
    x, y = race(lambda: call("PUT", f"/api/system/quota/depts/{fe['id']}", admin, {"monthlyLimit": 700_000}),
                lambda: call("PUT", f"/api/system/quota/depts/{be['id']}", admin, {"monthlyLimit": 700_000}))
    limits = sql(f"SELECT COALESCE(SUM(monthly_limit), 0) FROM sys_dept_quota WHERE dept_id IN ({fe['id']}, {be['id']})")[0][0]
    check("并发给两个兄弟部门各分 70 万（上级 100 万）：只有一个成功，合计不超过上级",
          sorted([x[0], y[0]]) == [200, 400] and int(limits) <= 1_000_000, (x[0], y[0], limits))
    for d in (fe, be, rd):
        call("PUT", f"/api/system/quota/depts/{d['id']}", admin, {"monthlyLimit": None})

    # ================================================== 10. 删除知识库与上传并发
    orphans = 0
    for i in range(4):
        st, res = call("POST", "/api/knowledge/bases", lead, {"name": f"并发删除{stamp}{i}", "visibility": "PRIVATE"})
        race_kb = res["data"]["id"]
        race(lambda: upload(lead, race_kb, f"竞争{i}.md", f"# 竞争 {i}\n\n{stamp}"),
             lambda: call("DELETE", f"/api/knowledge/bases/{race_kb}", lead))
        deleted = sql(f"SELECT deleted FROM knowledge_base WHERE id = {race_kb}")[0][0]
        live = int(sql(f"SELECT COUNT(*) FROM kb_document WHERE kb_id = {race_kb} AND deleted = 0")[0][0])
        if deleted == "1" and live > 0:
            orphans += 1
        if deleted == "0":
            for d in (call("GET", f"/api/knowledge/documents?kbId={race_kb}&size=50", lead)[1]["data"] or {}).get("records", []):
                wait_ready(lead, race_kb, d["id"], 30)
                call("DELETE", f"/api/knowledge/documents/{d['id']}", lead)
            call("DELETE", f"/api/knowledge/bases/{race_kb}", lead)
    check("删除知识库与上传并发 ×4：没有留下孤儿文档", orphans == 0, orphans)

    # ================================================== 11. 解析回调时文档已删除
    st, res = upload(lead, kb, f"回调竞态{stamp}.md", f"# 回调竞态\n\n内容 {stamp}")
    gone = res["data"]["id"]
    wait_ready(lead, kb, gone)
    call("DELETE", f"/api/knowledge/documents/{gone}", lead)
    st, _ = raw("POST", f"http://127.0.0.1:8082/internal/knowledge/documents/{gone}/ingest-result",
                {"status": "READY", "chunkCount": 1, "charCount": 1, "fullText": "x"}, INTERNAL)
    check("解析回调到达时文档已被删除：返回 404（Python 据此回滚刚写入的向量）", st == 404, st)

    # ================================================== 12. 对账清理残留向量
    st, res = upload(lead, kb, f"对账{stamp}.md", f"# 对账\n\n对账测试内容 {stamp}")
    stale = res["data"]["id"]
    wait_ready(lead, kb, stale)
    # 绕过删除事件直接软删除，模拟"删除事件丢失 / 解析与删除竞态"留下的残留向量
    sql(f"UPDATE kb_document SET deleted = 1 WHERE id = {stale}")
    sql(f"UPDATE knowledge_base SET document_count = GREATEST(0, document_count - 1) WHERE id = {kb}")
    check("残留向量存在（模拟漏删）", milvus_docs([stale]) > 0)
    st, res = raw("POST", AI + "/v1/index/reconcile", None, INTERNAL)
    live = [d["id"] for d in call("GET", f"/api/knowledge/documents?kbId={kb}&size=50", lead)[1]["data"]["records"]
            if d["status"] == "READY"]
    check("对账清掉已删除文档的残留向量，在用文档不受影响",
          st == 200 and res.get("removed", 0) >= 1 and milvus_docs([stale]) == 0
          and live and milvus_docs(live) > 0, (st, res, live))
    st, res = raw("POST", AI + "/v1/index/reconcile", None, INTERNAL)
    check("再次对账没有可清理的残留（幂等）", st == 200 and res.get("removed") == 0, res)
    # 同一篇文档在全文索引里也残留着（直接改库绕过了删除事件）：由知识服务的全文索引对账清理
    check("残留全文索引存在（模拟漏删）", es_has(stale) is True, es_has(stale))
    st, res = raw("POST", KNOWLEDGE + "/internal/knowledge/search-index/reconcile", None, INTERNAL)
    data = res.get("data") or {}
    check("全文索引对账清掉已删除文档的残留，在用文档不受影响",
          st == 200 and data.get("removed", 0) >= 1 and es_has(stale) is False
          and live and all(es_has(d) is True for d in live), (st, res, live))
    st, res = raw("POST", KNOWLEDGE + "/internal/knowledge/search-index/reconcile", None, INTERNAL)
    check("再次全文索引对账没有可清理的残留（幂等）", st == 200 and (res.get("data") or {}).get("removed") == 0, res)

    # 全文索引由知识服务按映射建（不靠 ES 自动推断）：别名指向物理索引，标题正文用 IK 分词，ID 是 keyword
    out = subprocess.run(["docker", "exec", "zhiwei-knowledge", "curl", "-s", "http://elasticsearch:9200/kb_document/_mapping"],
                         capture_output=True, text=True).stdout
    mappings = json.loads(out or "{}")
    physical = next(iter(mappings), "")
    props = (mappings.get(physical) or {}).get("mappings", {}).get("properties", {})
    check("全文索引经别名访问，物理索引带版本后缀", physical.startswith("kb_document_"), physical)
    check("标题和正文用 IK 分词（入库 ik_max_word、查询 ik_smart）",
          all(props.get(f, {}).get("analyzer") == "ik_max_word" and props.get(f, {}).get("search_analyzer") == "ik_smart"
              for f in ("title", "content")), {f: props.get(f) for f in ("title", "content")})
    check("知识库与上传者 ID 是 keyword（精确过滤）",
          all(props.get(f, {}).get("type") == "keyword" for f in ("kbId", "ownerId")), {f: props.get(f) for f in ("kbId", "ownerId")})

    # ================================================== 13. 删除时检索库宕机
    st, res = upload(lead, kb, f"宕机删除{stamp}.md", f"# 宕机删除\n\n宕机删除测试 {stamp}")
    down = res["data"]["id"]
    wait_ready(lead, kb, down)
    before_chunks = milvus_docs([down])
    docker("stop", "zhiwei-milvus")
    try:
        st, _ = call("DELETE", f"/api/knowledge/documents/{down}", lead)
        check("检索库宕机时删除文档照常成功", st == 200, st)
        time.sleep(8)
    finally:
        docker("start", "zhiwei-milvus")
    milvus_ok = healthy("zhiwei-milvus")
    gone_after = wait(lambda: milvus_docs([down]) == 0, 90, 3)
    check("检索库恢复后，删除事件重试成功，向量被真正删除（不再残留在检索里）",
          before_chunks > 0 and milvus_ok and gone_after, (before_chunks, milvus_ok, milvus_docs([down])))
    check("检索库宕机时删除：全文索引照常删除", es_has(down) is False, es_has(down))

    # ================================================== 13b. 删除时全文索引（ES）宕机
    st, res = upload(lead, kb, f"全文宕机{stamp}.md", f"# 全文宕机\n\n全文索引宕机删除测试 {stamp}")
    es_down = res["data"]["id"]
    wait_ready(lead, kb, es_down)
    indexed = es_has(es_down)
    docker("stop", "zhiwei-es")
    try:
        st, _ = call("DELETE", f"/api/knowledge/documents/{es_down}", lead)
        check("全文索引宕机时删除文档照常成功", st == 200, st)
    finally:
        docker("start", "zhiwei-es")
    es_ok = healthy("zhiwei-es")
    # 不手动对账：靠删除事件的延迟重试（30 秒一轮）在 ES 恢复后删掉索引
    es_gone = wait(lambda: es_has(es_down) is False, 120, 3)
    check("全文索引恢复后，清理消息延迟重试成功，索引被真正删除（不靠对账）",
          indexed is True and es_ok and es_gone, (indexed, es_ok, es_has(es_down)))

    # ================================================== 14. 服务端筛选：未读通知、待处理任务
    st, res = call("GET", "/api/notifications?page=1&size=5&unread=true", lead)
    unread_total = call("GET", "/api/notifications/unread-count", lead)[1]["data"]
    records = res["data"]["records"]
    check("只看未读：后端筛选，总数等于未读数，列表里没有已读", res["data"]["total"] == unread_total
          and all(not n["read"] for n in records), (res["data"]["total"], unread_total))
    st, res = call("GET", "/api/knowledge/tasks?status=ACTIVE&page=1&size=50", admin)
    active = res["data"]["records"]
    expected = int(sql("SELECT COUNT(*) FROM kb_revision_task WHERE status IN ('OPEN', 'IN_PROGRESS') "
                       "AND tenant_id = " + tenant_id)[0][0])
    check("待处理任务：后端按 OPEN + IN_PROGRESS 筛选，总数正确", res["data"]["total"] == expected
          and all(t["status"] in ("OPEN", "IN_PROGRESS") for t in active), (res["data"]["total"], expected))

    # ================================================== 15. 导出报表的公式注入
    st, _ = call("PUT", "/api/users/me", alice, {"nickname": "=SUM(1+1)"})
    check("把昵称改成公式（昵称不过滤这些字符，只在导出时转义）", st == 200, st)
    ask(alice, f"你好 {stamp}")
    # 前置条件：清掉管理员今天的导出计数（每天限 5 次，同一天反复跑测试会被正常地限流成 429）
    admin_id = sql("SELECT id FROM sys_user WHERE username = 'acme_admin'")[0][0]
    sql(f"DELETE FROM sys_export_quota WHERE user_id = {admin_id} AND stat_date = CURDATE()")
    redis("DEL", f"zw:export:quota:{admin_id}:{time.strftime('%Y%m%d')}")
    st, res = call("POST", "/api/admin/exports", admin, {})
    check("发起导出", st == 200, (st, res))
    export = res["data"]["id"]
    done_export = wait(lambda: sql(f"SELECT status FROM export_task WHERE id = {export}")[0][0] == "DONE", 30)
    content = ""
    if done_export:
        req = urllib.request.Request(f"{GW}/api/admin/exports/{export}/download")
        req.add_header("Authorization", "Bearer " + admin)
        content = urllib.request.urlopen(req, timeout=30).read().decode("utf-8-sig")
    check("导出报表里以 = 开头的昵称被转义为文本（防 CSV 公式注入）",
          done_export and "'=SUM(1+1)" in content and ",=SUM(1+1)" not in content, content[:300])
    call("PUT", "/api/users/me", alice, {"nickname": "Alice（前端工程师）"})

    # ================================================== 清理
    for status in ("", "SUPERSEDED"):
        for d in (call("GET", f"/api/knowledge/documents?kbId={kb}&size=100&status={status}", lead)[1].get("data") or {}).get("records", []):
            call("DELETE", f"/api/knowledge/documents/{d['id']}", lead)
    st, res = call("DELETE", f"/api/knowledge/bases/{kb}", lead)
    check("清理测试知识库", st == 200, (st, res))

    print(f"\n{len(FAILS)} failed")
    sys.exit(len(FAILS))
