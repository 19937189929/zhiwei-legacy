"""Check the Agent tool path keeps the tenant: alice asks which knowledge bases she has; the answer
must include a base shared to her department and nothing from another tenant."""
import json, sys, time, urllib.request
from _secrets import ADMIN_PASSWORD  # noqa: E402

GW = "http://127.0.0.1:8090"


def call(method, path, token=None, body=None):
    req = urllib.request.Request(GW + path, data=json.dumps(body).encode() if body is not None else None, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read().decode())


def login(t, u, p="Demo@123456"):
    return call("POST", "/api/auth/login", body={"tenantCode": t, "username": u, "password": p})["data"]["accessToken"]


lead, alice, admin = login("acme", "dev_lead"), login("acme", "alice"), login("zhiwei", "admin", ADMIN_PASSWORD)
stamp = str(int(time.time()))[-5:]
shared = call("POST", "/api/knowledge/bases", lead, {"name": f"研发共享手册{stamp}", "visibility": "DEPT"})["data"]["id"]
platform = call("POST", "/api/knowledge/bases", admin, {"name": f"平台内部资料{stamp}"})["data"]["id"]

req = urllib.request.Request(GW + "/api/chat/stream", method="POST",
                             data=json.dumps({"question": "我有哪些知识库？列出名称", "mode": "QA"}).encode())
req.add_header("Content-Type", "application/json")
req.add_header("Accept", "text/event-stream")
req.add_header("Authorization", "Bearer " + alice)
text, steps = "", []
with urllib.request.urlopen(req, timeout=120) as r:
    event = None
    for raw in r:
        line = raw.decode("utf-8").rstrip("\n")
        if line.startswith("event:"):
            event = line[6:].strip()
        elif line.startswith("data:"):
            payload = line[5:].strip()
            if event == "token":
                text += json.loads(payload).get("delta", "")
            elif event == "step":
                steps.append(payload[:160])
            elif event in ("done", "error"):
                print(event, payload[:200])
                break
print("steps:", *steps, sep="\n  ")
print("answer:", text[:600])
sees_shared = f"研发共享手册{stamp}" in text or any(f"研发共享手册{stamp}" in s for s in steps)
sees_other = f"平台内部资料{stamp}" in text or any(f"平台内部资料{stamp}" in s for s in steps)
print(("PASS " if sees_shared else "FAIL ") + "Agent 工具能看到部门共享给自己的知识库")
print(("PASS " if not sees_other else "FAIL ") + "Agent 工具看不到其他企业的知识库")
call("DELETE", f"/api/knowledge/bases/{shared}", lead)
call("DELETE", f"/api/knowledge/bases/{platform}", admin)
sys.exit(0 if sees_shared and not sees_other else 1)
call("DELETE", f"/api/knowledge/bases/{shared}", lead)
call("DELETE", f"/api/knowledge/bases/{platform}", admin)
