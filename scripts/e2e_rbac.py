"""End-to-end checks for multi-tenant / RBAC / knowledge sharing, through the gateway (:8090).

Usage: python scripts/e2e_rbac.py [http://127.0.0.1:8090]
Each check prints PASS/FAIL; exit code is the number of failures.
"""
import json
import sys
import time
import urllib.error
import urllib.request
from _secrets import ADMIN_PASSWORD  # noqa: E402

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8090"
FAILS = []


def call(method, path, token=None, body=None):
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method)
    req.add_header("Content-Type", "application/json; charset=utf-8")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            raw = r.read().decode("utf-8")
            return r.status, (json.loads(raw) if raw.strip().startswith("{") else raw)
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8")
        try:
            return e.code, json.loads(raw)
        except ValueError:
            return e.code, raw


def check(name, cond, detail=""):
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else f"  -> {detail}"))
    if not cond:
        FAILS.append(name)


def login(tenant, user, pwd="Demo@123456"):
    st, res = call("POST", "/api/auth/login", body={"tenantCode": tenant, "username": user, "password": pwd})
    if st != 200:
        raise SystemExit(f"login {tenant}/{user} failed: {st} {res}")
    return res["data"]["accessToken"]


def data(res):
    return res.get("data") if isinstance(res, dict) else None


def wait_ready():
    for _ in range(90):
        st, res = call("POST", "/api/auth/login", body={"tenantCode": "acme", "username": "alice", "password": "Demo@123456"})
        if st == 200:
            return
        time.sleep(2)
    raise SystemExit("gateway/user not ready")


def kb_names(token, scope="all"):
    st, res = call("GET", f"/api/knowledge/bases?scope={scope}", token)
    return st, [b["name"] for b in (data(res) or [])], (data(res) or [])


if __name__ == "__main__":
    wait_ready()
    tok = {
        "admin": login("zhiwei", "admin", ADMIN_PASSWORD),
        "acme_admin": login("acme", "acme_admin"),
        "dev_lead": login("acme", "dev_lead"),
        "hr_lead": login("acme", "hr_lead"),
        "alice": login("acme", "alice"),
        "bob": login("acme", "bob"),
        "kb_owner": login("acme", "kb_owner"),
        "partner_admin": login("partner", "partner_admin"),
    }
    stamp = str(int(time.time()))[-5:]

    # ---------------------------------------------------------------- 功能权限
    st, _ = call("GET", "/api/admin/dashboard", tok["alice"])
    check("普通成员访问运营看板被拒 403", st == 403, st)
    st, res = call("GET", "/api/admin/dashboard", tok["acme_admin"])
    check("租户管理员可访问运营看板", st == 200, (st, res))
    st, _ = call("GET", "/api/system/tenants", tok["acme_admin"])
    check("租户管理员不能访问平台租户管理 403", st == 403, st)
    st, res = call("GET", "/api/system/tenants", tok["admin"])
    check("平台超管可以看到全部租户", st == 200 and data(res)["total"] >= 2, (st, res))
    # ---------------------------------------------------------------- 每家企业自己的 Agent 配置
    st, res = call("GET", "/api/admin/agent-config", tok["acme_admin"])
    check("企业管理员可以查看本企业的 Agent 配置", st == 200, (st, res))
    acme_cfg = data(res)
    st, _ = call("GET", "/api/admin/agent-config", tok["alice"])
    check("普通成员没有 Agent 配置权限 403", st == 403, st)
    st, res = call("PUT", "/api/admin/agent-config", tok["acme_admin"], {
        "systemPrompt": acme_cfg["systemPrompt"], "model": "offline-default", "topK": 5,
        "enabledTools": acme_cfg["enabledTools"], "llmBaseUrl": "", "apiKey": "", "clearApiKey": False,
        "embeddingModel": ""})
    saved = data(res) or {}
    check("acme 保存自己的新版本（离线模式）", st == 200 and saved.get("version", 0) >= 1 and saved.get("online") is False,
          (st, res))
    partner_cfg = data(call("GET", "/api/admin/agent-config", tok["partner_admin"])[1]) or {}
    check("另一家企业看不到 acme 的配置（仍是自己的默认版本）",
          partner_cfg.get("topK") == 6 and partner_cfg.get("version") == 0, partner_cfg)
    st, res = call("PUT", "/api/admin/agent-config", tok["acme_admin"], {
        "systemPrompt": acme_cfg["systemPrompt"], "model": "offline-default", "topK": 6,
        "enabledTools": acme_cfg["enabledTools"], "llmBaseUrl": "https://relay.example.com/v1", "apiKey": "sk-e2e-test",
        "clearApiKey": False, "embeddingModel": ""})
    check("填了地址和密钥却没填对话模型 400", st == 400 and "对话模型" in res.get("message", ""), (st, res))
    # 审计日志不能出现明文密钥：保存一次带假密钥的配置，查审计，再立刻改回离线（后面的套件依赖 acme 是离线模式）
    fake_key = f"sk-e2e-audit-{stamp}"
    st, res = call("PUT", "/api/admin/agent-config", tok["acme_admin"], {
        "systemPrompt": acme_cfg["systemPrompt"], "model": "e2e-model", "topK": 6,
        "enabledTools": acme_cfg["enabledTools"], "llmBaseUrl": "https://relay.example.com/v1", "apiKey": fake_key,
        "clearApiKey": False, "embeddingModel": ""})
    check("保存带密钥的配置", st == 200, (st, res))
    st, res = call("PUT", "/api/admin/agent-config", tok["acme_admin"], {
        "systemPrompt": acme_cfg["systemPrompt"], "model": "offline-default", "topK": 6,
        "enabledTools": acme_cfg["enabledTools"], "llmBaseUrl": "", "apiKey": "", "clearApiKey": True,
        "embeddingModel": ""})
    check("改回离线模式", st == 200 and (data(res) or {}).get("online") is False, (st, res))
    logs = data(call("GET", "/api/admin/logs?page=1&size=20", tok["acme_admin"])[1]) or {}
    saves = [r for r in logs.get("records", []) if r.get("action") == "更新 Agent 配置"]
    check("审计日志记录了配置变更，API 密钥已打码", saves and all(fake_key not in r.get("detail", "") for r in saves)
          and any('"apiKey":"******"' in r.get("detail", "") for r in saves), [r.get("detail", "")[:160] for r in saves[:2]])

    # ---------------------------------------------------------------- 知识库共享
    st, res = call("POST", "/api/knowledge/bases", tok["alice"], {"name": f"Alice私有笔记{stamp}", "description": "e2e"})
    check("alice 新建私有知识库", st == 200, (st, res))
    alice_kb = data(res)["id"] if st == 200 else None
    st, res = call("POST", "/api/knowledge/bases", tok["alice"], {"name": f"Alice想共享{stamp}", "visibility": "TENANT"})
    check("普通成员没有共享权限，直接建全公司可见被拒 403", st == 403, (st, res))

    st, res = call("POST", "/api/knowledge/bases", tok["dev_lead"],
                   {"name": f"研发规范{stamp}", "description": "研发中心共享", "visibility": "DEPT"})
    check("dev_lead 新建部门可见知识库", st == 200, (st, res))
    dept_kb = data(res)["id"] if st == 200 else None

    _, names, _ = kb_names(tok["bob"], "shared")
    check("后端组 bob 能在『共享给我』看到研发中心的库", f"研发规范{stamp}" in names, names)
    check("bob 看不到 alice 的私有库", f"Alice私有笔记{stamp}" not in names, names)
    _, names, _ = kb_names(tok["hr_lead"])
    check("人力资源部看不到研发中心的部门库", f"研发规范{stamp}" not in names, names)

    st, res = call("GET", f"/api/knowledge/bases/{alice_kb}", tok["dev_lead"])
    check("研发负责人（数据范围覆盖前端组）可读 alice 私有库", st == 200 and data(res)["editable"], (st, res))
    st, _ = call("GET", f"/api/knowledge/bases/{alice_kb}", tok["hr_lead"])
    check("人力负责人读 alice 私有库 403", st == 403, st)
    st, res = call("GET", f"/api/knowledge/bases/{dept_kb}", tok["alice"])
    check("alice 读部门共享库可读但不可编辑", st == 200 and not data(res)["editable"], (st, res))
    st, _ = call("PUT", f"/api/knowledge/bases/{dept_kb}", tok["alice"], {"name": "改名", "description": ""})
    check("alice 修改别人的共享库 403", st == 403, st)

    st, res = call("PUT", f"/api/knowledge/bases/{dept_kb}/visibility", tok["dev_lead"], {"visibility": "TENANT"})
    check("dev_lead 把库改成全公司可见", st == 200, (st, res))
    _, names, _ = kb_names(tok["hr_lead"], "shared")
    check("改为全公司可见后人力资源部也能看到", f"研发规范{stamp}" in names, names)

    # ---------------------------------------------------------------- 租户隔离
    _, names, _ = kb_names(tok["admin"])
    check("平台租户看不到 acme 的知识库", f"研发规范{stamp}" not in names, names)
    st, _ = call("GET", f"/api/knowledge/bases/{dept_kb}", tok["admin"])
    check("跨租户按 ID 访问知识库 404（行级隔离，查不到）", st == 404, st)
    st, res = call("GET", "/api/system/users?page=1&size=50", tok["acme_admin"])
    users = [u["username"] for u in data(res)["records"]] if st == 200 else []
    check("acme 管理员的用户列表里没有平台租户的人", "admin" not in users and "alice" in users, users)

    # ---------------------------------------------------------------- 数据范围
    st, res = call("GET", "/api/system/users?page=1&size=50", tok["dev_lead"])
    users = sorted(u["username"] for u in data(res)["records"]) if st == 200 else []
    check("研发负责人只看到研发中心子树的成员", users == sorted(["alice", "bob", "dev_lead", "kb_owner"]), users)
    st, _ = call("PUT", "/api/system/users/" + str(data(call("GET", "/api/system/users?keyword=hr_lead", tok["acme_admin"])[1])["records"][0]["id"]) + "/quota",
                 tok["dev_lead"], {"monthlyTokenLimit": 1})
    check("研发负责人给范围外的 hr_lead 调额度 403", st == 403, st)

    # ---------------------------------------------------------------- 对话绑定共享库
    st, res = call("POST", "/api/conversations", tok["bob"], {"title": "e2e", "kbId": dept_kb, "mode": "QA"})
    check("bob 可以用共享知识库新建会话", st == 200, (st, res))
    st, res = call("POST", "/api/conversations", tok["bob"], {"title": "e2e", "kbId": alice_kb, "mode": "QA"})
    check("bob 不能用 alice 的私有库新建会话 403", st == 403, (st, res))

    # ---------------------------------------------------------------- 权限实时生效
    st, res = call("GET", "/api/system/roles", tok["acme_admin"])
    member = next(r for r in data(res) if r["code"] == "MEMBER")
    st, detail = call("GET", f"/api/system/roles/{member['id']}", tok["acme_admin"])
    original = data(detail)["menuIds"]
    reduced = [m for m in original if m not in ("10301",)]
    st, res = call("PUT", f"/api/system/roles/{member['id']}/menus", tok["acme_admin"], {"menuIds": reduced})
    check("租户管理员收回普通成员的『新建知识库』按钮", st == 200, (st, res))
    st, _ = call("POST", "/api/knowledge/bases", tok["alice"], {"name": "不该成功"})
    check("不用重新登录，alice 新建知识库立即 403", st == 403, st)
    st, me = call("GET", "/api/system/auth/me", tok["alice"])
    check("auth/me 的权限码里已没有 knowledge:base:create", "knowledge:base:create" not in data(me)["permissions"], data(me)["permissions"])
    call("PUT", f"/api/system/roles/{member['id']}/menus", tok["acme_admin"], {"menuIds": original})
    st, res = call("POST", "/api/knowledge/bases", tok["alice"], {"name": f"恢复后新建{stamp}"})
    check("恢复按钮后 alice 又能新建", st == 200, (st, res))
    if st == 200:
        call("DELETE", f"/api/knowledge/bases/{data(res)['id']}", tok["alice"])

    st, res = call("PUT", f"/api/system/roles/{member['id']}/menus", tok["dev_lead"], {"menuIds": original})
    check("部门负责人没有『分配权限』按钮 403", st == 403, st)
    st, res = call("PUT", f"/api/system/roles/{member['id']}/menus", tok["acme_admin"], {"menuIds": original + ["301"]})
    check("企业角色不能分配平台管理菜单 400", st == 400 and "平台运营功能" in res.get("message", ""), (st, res))
    st, res = call("GET", "/api/system/menus", tok["acme_admin"])
    menu_perms = []
    stack = list(data(res) or [])
    while stack:
        node = stack.pop()
        menu_perms.append(node.get("perm"))
        stack.extend(node.get("children") or [])
    check("企业能用平台管理以外的全部菜单（含 Agent 配置），没有套餐和账单",
          "console:agent:edit" in menu_perms and "platform:tenant:view" not in menu_perms
          and "console:bill:view" not in menu_perms, menu_perms)

    # ---------------------------------------------------------------- 租户停用
    st, res = call("GET", "/api/system/tenants?keyword=acme", tok["admin"])
    acme_id = data(res)["records"][0]["id"]
    st, _ = call("PUT", f"/api/system/tenants/{acme_id}/status", tok["admin"], {"status": 0})
    check("平台超管停用 acme", st == 200, st)
    st, res = call("GET", "/api/knowledge/bases", tok["alice"])
    check("停用后 acme 已签发的令牌立即 403 TENANT_DISABLED", st == 403 and res.get("code") == 40302, (st, res))
    st, res = call("POST", "/api/auth/login", body={"tenantCode": "acme", "username": "bob", "password": "Demo@123456"})
    check("停用后 acme 无法登录", st == 403 and res.get("code") == 40302, (st, res))
    call("PUT", f"/api/system/tenants/{acme_id}/status", tok["admin"], {"status": 1})
    st, _ = call("GET", "/api/knowledge/bases", tok["alice"])
    check("重新启用后恢复访问", st == 200, st)
    st, _ = call("PUT", "/api/system/tenants/1/status", tok["admin"], {"status": 0})
    check("平台租户不能被停用 403", st == 403, st)

    # ---------------------------------------------------------------- 清理
    for kb in (alice_kb, dept_kb):
        if kb:
            call("DELETE", f"/api/knowledge/bases/{kb}", tok["kb_owner"])
    print(f"\n{len(FAILS)} failed")
    sys.exit(len(FAILS))
