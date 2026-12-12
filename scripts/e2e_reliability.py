"""Runtime checks for: transactional outbox (incl. RabbitMQ outage), redundant-name sync, audit events,
department move, menu disable cascade. Usage: python scripts/e2e_reliability.py"""
import json
import subprocess
import sys
import time
import urllib.error
import urllib.request
from _secrets import ADMIN_PASSWORD, mysql_cmd, redis_cmd  # noqa: E402

GW = "http://127.0.0.1:8090"
FAILS = []


def call(method, path, token=None, body=None):
    req = urllib.request.Request(GW + path, data=json.dumps(body).encode() if body is not None else None, method=method)
    req.add_header("Content-Type", "application/json; charset=utf-8")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status, json.loads(r.read().decode() or "{}")
    except urllib.error.HTTPError as e:
        return e.code, json.loads(e.read().decode() or "{}")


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
    assert st == 200, (t, u, st, res)
    return res["data"]["accessToken"]


def wait_until(fn, timeout=60, step=1.0):
    end = time.time() + timeout
    while time.time() < end:
        value = fn()
        if value:
            return value
        time.sleep(step)
    return fn()


def kb_field(token, name, field):
    st, res = call("GET", "/api/knowledge/bases", token)
    for kb in res.get("data") or []:
        if kb["name"] == name:
            return kb.get(field)
    return None


if __name__ == "__main__":
    wait_until(lambda: call("POST", "/api/auth/login", body={"tenantCode": "acme", "username": "alice",
                                                             "password": "Demo@123456"})[0] == 200, 120, 2)
    lead, alice, acme, admin = login("acme", "dev_lead"), login("acme", "alice"), login("acme", "acme_admin"), \
        login("zhiwei", "admin", ADMIN_PASSWORD)
    KB = "研发中心技术规范"

    # ------------------------------------------------ 1. 正常路径：改昵称 -> outbox -> 知识服务同步冗余名称
    original = call("GET", "/api/users/me", lead)[1]["data"]["nickname"]
    call("PUT", "/api/users/me", lead, {"nickname": "张伟（改名测试）"})
    check("改昵称后知识库上的创建者名称经事件同步",
          wait_until(lambda: kb_field(alice, KB, "ownerName") == "张伟（改名测试）", 20), kb_field(alice, KB, "ownerName"))
    call("PUT", "/api/users/me", lead, {"nickname": original})
    rows = sql("SELECT status, COUNT(*) FROM sys_outbox_message WHERE producer='zhiwei-user' GROUP BY status")
    check("账号服务的事务消息都已送达（没有 PENDING 积压）",
          wait_until(lambda: not any(r[0] in ("PENDING", "SENDING") for r in
                                     sql("SELECT status FROM sys_outbox_message WHERE producer='zhiwei-user'")), 20), rows)

    # ------------------------------------------------ 2. MQ 宕机：消息落在事务消息表里，恢复后自动补投
    depts = call("GET", "/api/system/depts", acme)[1]["data"]
    rd = next(c for c in depts[0]["children"] if c["name"] == "研发中心")
    subprocess.run(["docker", "stop", "zhiwei-rabbitmq"], capture_output=True)
    try:
        st, res = call("PUT", f"/api/system/depts/{rd['id']}", acme,
                       {"parentId": rd["parentId"], "name": "研发中心（MQ宕机测试）", "sort": rd["sort"], "leaderId": rd["leaderId"]})
        check("MQ 宕机时改部门名照常成功（不依赖 MQ 可用）", st == 200, (st, res))
        time.sleep(3)
        pending = sql("SELECT COUNT(*) FROM sys_outbox_message WHERE producer='zhiwei-user' AND status IN ('PENDING','SENDING')")
        check("MQ 宕机期间事件留在事务消息表（PENDING）", int(pending[0][0]) >= 1, pending)
    finally:
        subprocess.run(["docker", "start", "zhiwei-rabbitmq"], capture_output=True)
    check("MQ 恢复后中继自动补投，冗余部门名称最终一致",
          wait_until(lambda: kb_field(alice, KB, "deptName") == "研发中心（MQ宕机测试）", 120, 3), kb_field(alice, KB, "deptName"))
    call("PUT", f"/api/system/depts/{rd['id']}", acme,
         {"parentId": rd["parentId"], "name": "研发中心", "sort": rd["sort"], "leaderId": rd["leaderId"]})
    wait_until(lambda: kb_field(alice, KB, "deptName") == "研发中心", 60, 2)

    # ------------------------------------------------ 3. 审计：系统管理的写操作经事件进入审计日志（密码脱敏）
    users = call("GET", "/api/system/users?keyword=bob", acme)[1]["data"]["records"]
    bob_id = users[0]["id"]
    def audit_rows():
        st, res = call("GET", "/api/admin/logs?page=1&size=50", acme)
        rows = [r for r in (res.get("data") or {}).get("records", []) if r["action"] in ("重置成员密码", "修改部门")]
        # 审计经 MQ 异步落库：要等两种操作都到齐，不能一看到早先的"修改部门"就返回
        return rows if {"重置成员密码", "修改部门"} <= {r["action"] for r in rows} else None
    st, res = call("PUT", f"/api/system/users/{bob_id}/password", acme, {"password": "Demo@123456"})
    check("重置成员密码成功", st == 200, (st, res))
    rows = wait_until(audit_rows, 30, 2)
    check("修改部门 / 重置密码都出现在本企业的审计日志里",
          {"重置成员密码", "修改部门"} <= {r["action"] for r in rows or []}, [r["action"] for r in rows or []])
    reset = next((r for r in rows or [] if r["action"] == "重置成员密码"), None)
    check("审计详情里的密码已脱敏", reset is not None and "Demo@123456" not in reset["detail"] and "******" in reset["detail"],
          reset and reset["detail"])
    st, res = call("GET", "/api/admin/logs?page=1&size=50", admin)
    check("平台租户看不到 acme 的审计记录",
          not any(r["action"] == "重置成员密码" and str(bob_id) in r["detail"] for r in res["data"]["records"]))

    # ------------------------------------------------ 4. 部门移动：整棵子树迁移、数据范围随之变化、禁止成环
    fe = next(c for c in rd["children"] if c["name"] == "前端组")
    sales = next(c for c in depts[0]["children"] if c["name"] == "销售部")
    st, res = call("PUT", f"/api/system/depts/{fe['id']}", acme,
                   {"parentId": sales["id"], "name": "前端组", "sort": fe["sort"], "leaderId": fe["leaderId"]})
    check("把前端组移到销售部下", st == 200, (st, res))
    anc = sql(f"SELECT ancestors FROM sys_dept WHERE id={fe['id']}")[0][0]
    check("前端组的祖先路径已改写", anc.endswith("," + sales["id"]), anc)
    users = [u["username"] for u in call("GET", "/api/system/users?page=1&size=50", lead)[1]["data"]["records"]]
    check("移走后研发负责人的数据范围里不再有 alice（权限版本已失效重算）", "alice" not in users, users)
    st, res = call("PUT", f"/api/system/depts/{rd['id']}", acme,
                   {"parentId": rd["children"][-1]["id"], "name": "研发中心", "sort": rd["sort"], "leaderId": rd["leaderId"]})
    check("不能把研发中心移到自己的下级（后端组）之下 400", st == 400, (st, res))
    call("PUT", f"/api/system/depts/{fe['id']}", acme,
         {"parentId": rd["id"], "name": "前端组", "sort": fe["sort"], "leaderId": fe["leaderId"]})
    users = [u["username"] for u in call("GET", "/api/system/users?page=1&size=50", lead)[1]["data"]["records"]]
    check("移回后 alice 回到研发负责人的范围", "alice" in users, users)

    # ------------------------------------------------ 5. 平台停用一个菜单：所有企业立即失去对应权限，恢复后立即回来
    xh = login("partner", "partner_admin")
    before = call("GET", "/api/system/auth/me", xh)[1]["data"]["permissions"]
    st, res = call("PUT", "/api/system/menus/205", admin, {"status": 0})
    check("平台停用『菜单管理』", st == 200, (st, res))
    after = call("GET", "/api/system/auth/me", xh)[1]["data"]["permissions"]
    check("合作伙伴企业立即失去 system:menu:view（授权快照按租户版本失效）",
          "system:menu:view" in before and "system:menu:view" not in after, (before, after))
    call("PUT", "/api/system/menus/205", admin, {"status": 1})
    restored = call("GET", "/api/system/auth/me", xh)[1]["data"]["permissions"]
    check("恢复后立即拿回（角色上的菜单没有被删除）", "system:menu:view" in restored, restored)
    print(f"\n{len(FAILS)} failed")
    sys.exit(len(FAILS))
