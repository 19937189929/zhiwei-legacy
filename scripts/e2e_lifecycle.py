"""Runtime checks for document security levels and the document lifecycle (versions, expiry, revision tasks,
knowledge gaps). Real uploads, real parsing by the Python service, real chat. Usage: python scripts/e2e_lifecycle.py"""
import json
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timedelta
from _secrets import mysql_cmd  # noqa: E402

GW = "http://127.0.0.1:8090"
FAILS = []


def call(method, path, token=None, body=None, raw=False):
    req = urllib.request.Request(GW + path, data=json.dumps(body).encode() if body is not None else None, method=method)
    req.add_header("Content-Type", "application/json; charset=utf-8")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            data = r.read()
            return r.status, (data if raw else json.loads(data.decode() or "{}"))
    except urllib.error.HTTPError as e:
        data = e.read()
        try:
            return e.code, json.loads(data.decode() or "{}")
        except ValueError:
            return e.code, {}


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
    citations, meta, event = [], {}, None
    with _open_stream(req) as r:
        for raw in r:
            line = raw.decode("utf-8").rstrip("\n")
            if line.startswith("event:"):
                event = line[6:].strip()
            elif line.startswith("data:"):
                data = json.loads(line[5:].strip())
                if event == "meta":
                    meta = data
                elif event == "citations":
                    citations = data
                elif event in ("done", "error"):
                    break
    return meta.get("conversationId"), [c.get("documentId") for c in citations]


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


def wait_ready(token, kb_id, doc_id, timeout=90):
    end = time.time() + timeout
    while time.time() < end:
        st, res = call("GET", f"/api/knowledge/bases/{kb_id}/documents?page=1&size=50", token)
        for d in (res.get("data") or {}).get("records", []):
            if d["id"] == doc_id and d["status"] in ("READY", "FAILED"):
                return d["status"]
        time.sleep(2)
    return "TIMEOUT"


def doc_ids(token, kb_id):
    st, res = call("GET", f"/api/knowledge/bases/{kb_id}/documents?page=1&size=50", token)
    return {d["id"] for d in (res.get("data") or {}).get("records", [])}


def audited(token, action, needle, timeout=15):
    """轮询审计日志，直到出现指定动作且 target / detail 包含 needle 的记录。"""
    end = time.time() + timeout
    while time.time() < end:
        if any(needle in (l["target"] + l["detail"]) for l in logs(token, action)):
            return True
        time.sleep(1)
    return False


def logs(token, action):
    st, res = call("GET", "/api/admin/logs?page=1&size=100", token)
    return [r for r in (res.get("data") or {}).get("records", []) if r["action"] == action]


if __name__ == "__main__":
    lead, alice, kbo, acme = login("acme", "dev_lead"), login("acme", "alice"), login("acme", "kb_owner"), \
        login("acme", "acme_admin")
    stamp = str(int(time.time()))[-5:]
    st, res = call("POST", "/api/knowledge/bases", lead,
                   {"name": f"研发规范-密级测试{stamp}", "description": "e2e", "visibility": "DEPT"})
    kb = res["data"]["id"]

    # ------------------------------------------------ 密级
    st, res = upload(lead, kb, "越权机密.md", "测试", securityLevel=3)
    check("部门负责人（可见到内部）不能上传机密文档 403", st == 403, (st, res))
    st, res = upload(lead, kb, f"发布流程{stamp}.md",
                     "# 发布流程\n\n每周四晚上八点发布。发布前需要两名工程师代码评审，并在发布群里同步变更清单。", securityLevel=2)
    doc_a = res["data"]["id"]
    st, res = upload(kbo, kb, f"核心架构{stamp}.md",
                     "# 核心架构（机密）\n\n数据库主密码轮换周期为三十天，堡垒机登录需要硬件令牌，主密码由安全组保管。", securityLevel=3)
    check("知识管理员（可见到机密）可以往研发中心的库上传机密文档", st == 200, (st, res))
    doc_b = res["data"]["id"]
    check("两篇文档解析完成", wait_ready(lead, kb, doc_a) == "READY" and wait_ready(kbo, kb, doc_b) == "READY")

    check("普通成员 alice 的文档列表里看不到机密文档", doc_ids(alice, kb) == {doc_a}, doc_ids(alice, kb))
    check("知识管理员能看到两篇", doc_ids(kbo, kb) >= {doc_a, doc_b})
    st, _ = call("GET", f"/api/knowledge/documents/{doc_b}/download", alice, raw=True)
    check("alice 下载机密文档 403", st == 403, st)
    st, _ = call("GET", f"/api/knowledge/documents/{doc_b}/download", kbo, raw=True)
    check("知识管理员可以下载机密文档", st == 200, st)
    check("下载机密文档写入审计日志", audited(acme, "下载机密文档", doc_b))
    hits = call("GET", f"/api/knowledge/search?keyword={urllib.parse.quote('主密码')}&kbId={kb}", alice)[1].get("data") or []
    check("alice 全文检索搜不到机密文档", all(h["documentId"] != doc_b for h in hits), hits)
    hits = call("GET", f"/api/knowledge/search?keyword={urllib.parse.quote('主密码')}&kbId={kb}", kbo)[1].get("data") or []
    check("知识管理员能搜到机密文档", any(h["documentId"] == doc_b for h in hits), hits)

    conv_alice, cited = ask(alice, "数据库主密码轮换周期是多少？", kb_id=kb)
    check("alice 提问时检索排除机密文档，回答不会引用它", doc_b not in cited, cited)
    conv_kbo, cited = ask(kbo, "数据库主密码轮换周期是多少？", kb_id=kb)
    check("知识管理员提问可以引用机密文档", doc_b in cited, cited)
    check("回答引用机密文档写入审计日志", audited(acme, "回答引用机密文档", doc_b))

    st, _ = call("PUT", f"/api/knowledge/documents/{doc_a}/security-level", kbo, {"level": 3})
    check("知识管理员把发布流程调成机密后 alice 立即看不到", st == 200 and doc_a not in doc_ids(alice, kb))
    call("PUT", f"/api/knowledge/documents/{doc_a}/security-level", kbo, {"level": 2})
    st, _ = call("PUT", f"/api/knowledge/documents/{doc_a}/security-level", lead, {"level": 3})
    check("可见到内部的人不能把文档调成机密 403", st == 403, st)

    # ------------------------------------------------ 修订任务：差评率高 -> 自动建任务 -> 超期升级
    sql(f"UPDATE kb_document SET cite_count = 10, neg_count = 5 WHERE id = {doc_a}")
    st, res = call("POST", "/api/knowledge/tasks/scan", kbo)
    check("扫描为差评率 50% 的文档建了修订任务", st == 200 and res["data"].get("negative", 0) >= 1, (st, res))
    mine = call("GET", "/api/knowledge/tasks/mine", lead)[1]["data"]["records"]
    task = next((t for t in mine if t["documentId"] == doc_a and t["reason"] == "NEGATIVE_FEEDBACK"), None)
    check("任务派给知识库创建者（研发负责人），出现在他的『我的任务』", task is not None, mine)
    st, res = call("POST", "/api/knowledge/tasks/scan", kbo)
    check("重复扫描不会重复建任务", st == 200 and res["data"].get("negative", 0) == 0, res)
    st, res = call("PUT", f"/api/knowledge/tasks/{task['id']}", alice, {"status": "DONE"})
    check("别人（普通成员）不能处理不属于自己的任务 403", st == 403, st)
    call("PUT", f"/api/knowledge/tasks/{task['id']}", lead, {"status": "IN_PROGRESS"})
    sql(f"UPDATE kb_revision_task SET due_at = NOW() - INTERVAL 1 DAY WHERE id = {task['id']}")
    st, res = call("POST", "/api/knowledge/tasks/scan", kbo)
    check("超期任务被升级", st == 200 and res["data"].get("escalated", 0) >= 1, res)

    def admin_notified():
        st, res = call("GET", "/api/notifications?page=1&size=20", acme)
        return any("下属的修订任务超期" in n["title"] for n in res["data"]["records"])
    check("升级通知发给了研发负责人的上级（企业管理员）", any(admin_notified() or time.sleep(1) for _ in range(10)))

    # ------------------------------------------------ 新版本：旧版本退出检索、相关任务自动完成
    st, res = upload(lead, kb, f"发布流程{stamp}-v2.md",
                     "# 发布流程（第二版）\n\n每周二和周四晚上八点发布。发布前需要两名工程师评审并通过自动化回归。",
                     securityLevel=2, replaceDocumentId=doc_a)
    doc_a2 = res["data"]["id"]
    check("新版本解析完成", wait_ready(lead, kb, doc_a2) == "READY")
    time.sleep(2)
    status = sql(f"SELECT status, superseded_by FROM kb_document WHERE id = {doc_a}")[0]
    check("旧版本被标记为 SUPERSEDED", status == ["SUPERSEDED", doc_a2], status)
    check("列表里只剩新版本", doc_a not in doc_ids(lead, kb) and doc_a2 in doc_ids(lead, kb))
    # 前端列表接口走 XML 显式列清单：新增的版本 / 有效期字段必须一起查出来
    listed = {d["id"]: d for d in call("GET", f"/api/knowledge/documents?kbId={kb}&size=50", lead)[1]["data"]["records"]}
    check("文档列表返回版本号与版本组", listed.get(doc_a2, {}).get("versionNo") == 2
          and listed.get(doc_a2, {}).get("versionGroupId") == doc_a, listed.get(doc_a2))
    versions = call("GET", f"/api/knowledge/documents/{doc_a2}/versions", lead)[1]["data"]
    check("版本历史有 v2 和 v1", [v["versionNo"] for v in versions] == [2, 1], [v["versionNo"] for v in versions])
    done = sql(f"SELECT status FROM kb_revision_task WHERE id = {task['id']}")[0][0]
    check("旧版本上的修订任务自动完成", done == "DONE", done)

    # ------------------------------------------------ 有效期：过期文档不再用于回答，并生成任务
    past = (datetime.now() - timedelta(days=1)).strftime("%Y-%m-%dT%H:%M:%S")
    st, _ = call("PUT", f"/api/knowledge/documents/{doc_b}/expiry", kbo, {"expireAt": past})
    st, res = call("POST", "/api/knowledge/tasks/scan", kbo)
    check("已过期文档生成 EXPIRED 任务", st == 200 and res["data"].get("expired", 0) >= 1, res)
    listed = {d["id"]: d for d in call("GET", f"/api/knowledge/documents?kbId={kb}&size=50", kbo)[1]["data"]["records"]}
    check("文档列表返回有效期", (listed.get(doc_b) or {}).get("expireAt", "")[:10] == past[:10], listed.get(doc_b))
    _, cited = ask(kbo, "数据库主密码轮换周期是多少？", conversation_id=conv_kbo)
    check("过期后的机密文档不再被引用", doc_b not in cited, cited)

    # ------------------------------------------------ 知识缺口
    conv, _ = ask(alice, "公司年会在哪个城市举办？", conversation_id=conv_alice)
    ask(alice, "请问，公司年会在哪个城市举办", conversation_id=conv_alice)

    def gap():
        st, res = call("GET", f"/api/knowledge/gaps?kbId={kb}", acme)
        return next((g for g in (res.get("data") or {}).get("records", []) if "年会" in g["question"]), None)
    found = None
    for _ in range(15):
        found = gap()
        if found and found["askCount"] >= 2:
            break
        time.sleep(1)
    check("两次换说法的同一个问题聚合成一条知识缺口（2 次）", found is not None and found["askCount"] == 2, found)
    if found:
        st, res = call("POST", f"/api/knowledge/gaps/{found['id']}/task", acme)
        check("知识缺口一键生成补充任务", st == 200, (st, res))
        mine = call("GET", "/api/knowledge/tasks/mine", lead)[1]["data"]["records"]
        check("补充任务派给了知识库创建者", any(t["reason"] == "KNOWLEDGE_GAP" for t in mine))
    st, _ = call("GET", "/api/knowledge/gaps", alice)
    check("普通成员没有知识缺口菜单 403", st == 403, st)
    # 由数据类工具回答的问题（额度、用量）没有引用是正常的，不是知识库缺资料
    ask(alice, "我这个月的额度还剩多少？", conversation_id=conv_alice)
    time.sleep(3)
    quota_gap = sql(f"SELECT COUNT(*) FROM kb_gap_question WHERE kb_id = {kb} AND question LIKE '%额度还剩%'")[0][0]
    check("工具回答的额度问题不上报知识缺口", quota_gap == "0", quota_gap)

    # ------------------------------------------------ 清理：删文档关闭其任务，删知识库关闭剩余任务、忽略缺口
    for status in ("", "SUPERSEDED"):
        for d in call("GET", f"/api/knowledge/documents?kbId={kb}&size=100&status={status}", lead)[1]["data"]["records"]:
            call("DELETE", f"/api/knowledge/documents/{d['id']}", lead)
    # dev_lead 看不到 kb_owner 上传的机密文档，删不掉它；知识库也不能因此被连带删除
    st, res = call("DELETE", f"/api/knowledge/bases/{kb}", lead)
    check("库里还有看不到的机密文档时拒绝删除知识库", st == 400 and "无权查看" in res.get("message", ""), (st, res))
    call("DELETE", f"/api/knowledge/documents/{doc_b}", kbo)
    left = sql(f"SELECT COUNT(*) FROM kb_revision_task WHERE document_id = {doc_b} AND status IN ('OPEN','IN_PROGRESS')")[0][0]
    check("删除文档后它名下的修订任务被关闭", left == "0", left)
    st, res = call("DELETE", f"/api/knowledge/bases/{kb}", lead)
    check("删除知识库", st == 200, (st, res))
    left = sql(f"SELECT COUNT(*) FROM kb_document WHERE kb_id = {kb} AND deleted = 0")[0][0]
    check("历史版本随知识库一起清理", left == "0", left)
    left = sql(f"SELECT COUNT(*) FROM kb_revision_task WHERE kb_id = {kb} AND status IN ('OPEN','IN_PROGRESS')")[0][0]
    check("删除知识库后库下没有未完成的任务（含知识缺口任务）", left == "0", left)
    left = sql(f"SELECT COUNT(*) FROM kb_gap_question WHERE kb_id = {kb} AND status = 'OPEN'")[0][0]
    check("删除知识库后库下没有待处理的知识缺口", left == "0", left)

    print(f"\n{len(FAILS)} failed")
    sys.exit(len(FAILS))
