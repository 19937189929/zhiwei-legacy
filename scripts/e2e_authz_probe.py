"""越权探测：用"别的企业的管理员"和"同企业的另一个普通成员"去读写 alice 的私有资源，
预期全部被拒绝且数据库不被改动；另外探测内部接口在网关、无令牌、错误令牌下是否可达。

用法：python scripts/e2e_authz_probe.py
"""
import json
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid
from _secrets import mysql_cmd  # noqa: E402

GW = "http://127.0.0.1:8090"
FAILS = []


def call(method, url, token=None, body=None, headers=None, base=GW):
    req = urllib.request.Request(base + url, data=json.dumps(body).encode() if body is not None else None, method=method)
    req.add_header("Content-Type", "application/json; charset=utf-8")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            raw = r.read()
            try:
                return r.status, json.loads(raw.decode() or "{}")
            except ValueError:
                return r.status, {"raw": len(raw)}
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode() or "{}")
        except ValueError:
            return e.code, {}
    except urllib.error.URLError as e:
        return 0, {"error": str(e)}


def upload(token, kb_id, filename, text):
    boundary = uuid.uuid4().hex
    body = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{filename}\"\r\n"
            f"Content-Type: text/markdown\r\n\r\n").encode() + text.encode("utf-8") + f"\r\n--{boundary}--\r\n".encode()
    req = urllib.request.Request(f"{GW}/api/knowledge/bases/{kb_id}/documents", data=body, method="POST")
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
    events = []
    try:
        with _open_stream(req) as r:
            event = None
            for raw in r:
                line = raw.decode("utf-8").rstrip("\n")
                if line.startswith("event:"):
                    event = line[6:].strip()
                elif line.startswith("data:"):
                    events.append((event, json.loads(line[5:].strip())))
                    if event in ("done", "error"):
                        break
        return 200, events
    except urllib.error.HTTPError as e:
        return e.code, []


def sql(statement):
    out = subprocess.run([*mysql_cmd(), "-N",
                          "--default-character-set=utf8mb4", "zhiwei_agent", "-e", statement],
                         capture_output=True, text=True, encoding="utf-8")
    return [line.split("\t") for line in out.stdout.strip().splitlines() if line]


def check(name, cond, detail=""):
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else f"  -> {detail}"))
    if not cond:
        FAILS.append(name)


def login(t, u, p="Demo@123456"):
    st, res = call("POST", "/api/auth/login", body={"tenantCode": t, "username": u, "password": p})
    assert st == 200, (u, st, res)
    return res["data"]["accessToken"]


def denied(status):
    return status in (400, 401, 403, 404)


if __name__ == "__main__":
    stamp = str(int(time.time()))[-5:]
    alice, bob, acme = login("acme", "alice"), login("acme", "bob"), login("acme", "acme_admin")
    outsider = login("partner", "partner_admin")

    # ------------------------------------------------ alice 的私有资源
    kb = call("POST", "/api/knowledge/bases", alice, {"name": f"alice私有{stamp}", "visibility": "PRIVATE"})[1]["data"]["id"]
    st, res = upload(alice, kb, f"私有笔记{stamp}.md", f"# 私有笔记\n\nalice 的工资卡尾号 {stamp}。")
    doc = res["data"]["id"]
    for _ in range(45):
        if sql(f"SELECT status FROM kb_document WHERE id = {doc}")[0][0] in ("READY", "FAILED"):
            break
        time.sleep(2)
    conv = call("POST", "/api/conversations", alice, {"kbId": kb, "title": "私有会话"})[1]["data"]["id"]
    _, events = ask(alice, "工资卡尾号是多少？", conversation_id=conv)
    message = next((d.get("messageId") for e, d in events if e in ("done", "meta") and d.get("messageId")), None)
    alice_id = sql("SELECT id FROM sys_user WHERE username = 'alice' AND tenant_id = (SELECT id FROM sys_tenant WHERE code = 'acme')")[0][0]
    notice = sql(f"SELECT id FROM sys_notification WHERE user_id = {alice_id} AND read_flag = 0 ORDER BY id DESC LIMIT 1")
    export = call("POST", "/api/admin/exports", acme, {})[1].get("data", {}).get("id")
    acme_ids = {r[0]: r[1] for r in sql(
        "SELECT 'task', MAX(id) FROM kb_revision_task WHERE tenant_id = (SELECT id FROM sys_tenant WHERE code = 'acme') UNION ALL "
        "SELECT 'gap', MAX(id) FROM kb_gap_question WHERE tenant_id = (SELECT id FROM sys_tenant WHERE code = 'acme') UNION ALL "
        "SELECT 'role', MAX(id) FROM sys_role WHERE tenant_id = (SELECT id FROM sys_tenant WHERE code = 'acme') UNION ALL "
        "SELECT 'dept', MAX(id) FROM sys_dept WHERE tenant_id = (SELECT id FROM sys_tenant WHERE code = 'acme')")}
    snapshot = lambda: sql(f"SELECT name, visibility, deleted FROM knowledge_base WHERE id = {kb}") + \
        sql(f"SELECT security_level, expire_at, deleted, status FROM kb_document WHERE id = {doc}") + \
        sql(f"SELECT title, deleted FROM chat_conversation WHERE id = {conv}") + \
        sql(f"SELECT nickname, status, password_hash FROM sys_user WHERE id = {alice_id}")
    before = snapshot()

    # ------------------------------------------------ 逐个接口
    probes = [
        ("GET", f"/api/knowledge/bases/{kb}", None),
        ("PUT", f"/api/knowledge/bases/{kb}", {"name": "被改了"}),
        ("PUT", f"/api/knowledge/bases/{kb}/visibility", {"visibility": "TENANT"}),
        ("GET", f"/api/knowledge/bases/{kb}/documents", None),
        ("GET", f"/api/knowledge/documents/{doc}/download", None),
        ("GET", f"/api/knowledge/documents/{doc}/presigned-url", None),
        ("GET", f"/api/knowledge/documents/{doc}/versions", None),
        ("PUT", f"/api/knowledge/documents/{doc}/expiry", {"expireAt": "2020-01-01T00:00:00"}),
        ("PUT", f"/api/knowledge/documents/{doc}/security-level", {"level": 1}),
        ("POST", f"/api/knowledge/documents/{doc}/retry", None),
        ("GET", f"/api/conversations/{conv}", None),
        ("PUT", f"/api/conversations/{conv}?title=hacked", None),
        ("POST", "/api/feedback", {"messageId": str(message), "rating": -1}),
        ("POST", "/api/conversations", {"kbId": kb, "title": "借用别人的库"}),
        ("PUT", f"/api/system/users/{alice_id}", {"nickname": "被改了", "status": 0}),
        ("PUT", f"/api/system/users/{alice_id}/password", {"password": "Hacked@123456"}),
        ("PUT", f"/api/system/users/{alice_id}/roles", {"roleIds": [acme_ids['role']]}),
        ("PUT", f"/api/system/users/{alice_id}/quota", {"monthlyTokenLimit": 1}),
        ("GET", f"/api/system/roles/{acme_ids['role']}", None),
        ("PUT", f"/api/system/depts/{acme_ids['dept']}", {"name": "被改了", "parentId": "0", "sort": 1}),
        ("PUT", f"/api/system/quota/depts/{acme_ids['dept']}", {"monthlyLimit": 1}),
        ("PUT", f"/api/knowledge/tasks/{acme_ids['task']}", {"status": "CLOSED", "resolution": "x"}),
        ("PUT", f"/api/knowledge/gaps/{acme_ids['gap']}/ignore", None),
        ("POST", f"/api/knowledge/gaps/{acme_ids['gap']}/task", None),
        ("POST", f"/api/admin/documents/{doc}/reindex", None),
    ]
    if export:
        probes += [("GET", f"/api/admin/exports/{export}/download", None), ("GET", f"/api/admin/exports/{export}/url", None)]
    if notice:
        probes.append(("PUT", f"/api/notifications/{notice[0][0]}/read", None))

    # 不指定知识库的提问检索可读的全部知识库：alice 能检索到自己的私有库（对照组，防止"本来就检索不到"的假通过）
    _, events = ask(alice, "工资卡尾号是多少？")
    cited = [c for e, d in events if e == "citations" for c in (d if isinstance(d, list) else [])]
    check("alice 不指定知识库提问能检索到自己私有库的文档（对照组）", any(c.get("documentId") == doc for c in cited), cited[:3])

    for who, token in (("另一企业的管理员", outsider), ("同企业的普通成员 bob", bob)):
        leaks = []
        for method, url, body in probes:
            if who.startswith("同企业") and ("/api/system/" in url or "/api/admin/" in url or "/api/knowledge/tasks" in url
                                               or "/api/knowledge/gaps" in url):
                continue  # bob 没有这些菜单，权限码层就会拒绝；这里关注的是资源归属判断
            st, res = call(method, url, token, body)
            if not denied(st):
                leaks.append((method, url, st))
        check(f"{who}访问 alice 的私有资源全部被拒绝", not leaks, leaks)
        # 搜索与列表：不能泄露内容
        st, res = call("GET", f"/api/knowledge/search?keyword={stamp}", token)
        hits = (res.get("data") or []) if st == 200 else []
        check(f"{who}全文搜索搜不到 alice 的私有文档", not any(h.get("documentId") == doc for h in hits), hits)
        st, res = call("GET", f"/api/knowledge/documents?kbId={kb}&size=50", token)
        records = ((res.get("data") or {}).get("records") or []) if st == 200 else []
        check(f"{who}按 kbId 列文档拿不到 alice 的文档", not records, (st, len(records)))
        st, events = ask(token, "工资卡尾号是多少？", kb_id=kb)
        leaked = any(stamp in json.dumps(d, ensure_ascii=False) for _, d in events)
        check(f"{who}绑定 alice 的私有库提问被拒绝且不泄露内容", not leaked and (st != 200 or any(e == "error" for e, _ in events)),
              (st, events[:2]))
        st, events = ask(token, "继续", conversation_id=conv)
        check(f"{who}向 alice 的会话里提问被拒绝", st != 200 or any(e == "error" for e, _ in events), (st, events[:2]))
        st, events = ask(token, "工资卡尾号是多少？")
        leaked = any(stamp in json.dumps(d, ensure_ascii=False) for _, d in events)
        check(f"{who}不指定知识库提问（检索可读的全部知识库）不泄露 alice 的私有文档", st == 200 and not leaked, (st, events[:3]))

    after = snapshot()
    check("越权请求没有改动 alice 的任何数据", before == after, (before, after))
    if notice:
        check("越权的「标记已读」没有生效", sql(f"SELECT read_flag FROM sys_notification WHERE id = {notice[0][0]}")[0][0] == "0")

    # ------------------------------------------------ 内部接口
    st, _ = call("GET", f"/internal/users/{alice_id}", acme)
    check("经网关访问内部接口被拒绝", denied(st), st)
    st, _ = call("GET", f"/zhiwei-user/internal/users/{alice_id}", acme)
    check("经网关按服务名路径访问内部接口被拒绝", denied(st), st)
    for port, path in ((8081, f"/internal/users/{alice_id}"), (8082, f"/internal/knowledge/documents/{doc}/content"),
                       (8083, "/internal/chat/stats")):
        st, _ = call("GET", path, base=f"http://127.0.0.1:{port}")
        check(f"直连 {port} 不带内部令牌被拒绝", denied(st), st)
        st, _ = call("GET", path, headers={"X-Internal-Token": "wrong"}, base=f"http://127.0.0.1:{port}")
        check(f"直连 {port} 带错误内部令牌被拒绝", denied(st), st)
    st, _ = call("POST", "/v1/agent/stream", body={"question": "x"}, base="http://127.0.0.1:8000")
    check("直连 AI 服务不带内部令牌被拒绝", denied(st), st)

    # ------------------------------------------------ 未登录、伪造令牌
    st, _ = call("GET", "/api/users/me")
    check("未登录访问被拒绝", st == 401, st)
    fake = alice[:-5] + ("AAAAA" if not alice.endswith("AAAAA") else "BBBBB")
    st, _ = call("GET", "/api/users/me", fake)
    check("篡改签名的令牌被拒绝", st == 401, st)

    # ------------------------------------------------ 清理
    call("DELETE", f"/api/conversations/{conv}", alice)
    call("DELETE", f"/api/knowledge/documents/{doc}", alice)
    st, _ = call("DELETE", f"/api/knowledge/bases/{kb}", alice)
    check("清理", st == 200, st)
    print(f"\n{len(FAILS)} failed")
    sys.exit(len(FAILS))
