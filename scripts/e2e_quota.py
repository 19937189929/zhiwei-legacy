"""Runtime checks for the tenant -> dept -> user quota pool (enterprise-internal limits, default unlimited).
Usage: python scripts/e2e_quota.py"""
import json
import subprocess
import sys
import time
import urllib.error
import urllib.request
from datetime import date
from _secrets import ADMIN_PASSWORD, mysql_cmd  # noqa: E402

GW = "http://127.0.0.1:8090"
INTERNAL = {"X-Internal-Token": "zhiwei-internal-dev-token"}
FAILS = []


def call(method, url, token=None, body=None, headers=None):
    full = url if url.startswith("http") else GW + url
    req = urllib.request.Request(full, data=json.dumps(body).encode() if body is not None else None, method=method)
    req.add_header("Content-Type", "application/json; charset=utf-8")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    for k, v in (headers or {}).items():
        req.add_header(k, v)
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
    return res["data"]


def reserve(user_id, tenant_id, tokens):
    """Simulate the chat service reserving quota (internal API, with the tenant header like Feign sends)."""
    return call("POST", "http://127.0.0.1:8081/internal/users/quota/reserve",
                body={"userId": user_id, "tokens": tokens}, headers={**INTERNAL, "X-Tenant-Id": tenant_id})


def settle(user_id, tenant_id, reservation, tokens):
    return call("POST", "http://127.0.0.1:8081/internal/users/quota/settle",
                body={"userId": user_id, "reservationId": reservation, "tokens": tokens},
                headers={**INTERNAL, "X-Tenant-Id": tenant_id})


def release(user_id, tenant_id, reservation):
    return call("POST", "http://127.0.0.1:8081/internal/users/quota/release",
                body={"userId": user_id, "reservationId": reservation}, headers={**INTERNAL, "X-Tenant-Id": tenant_id})


def node(tree, name):
    for n in tree:
        if n["name"] == name:
            return n
        found = node(n["children"], name)
        if found:
            return found
    return None


if __name__ == "__main__":
    for _ in range(60):
        try:
            if call("POST", "/api/auth/login", body={"tenantCode": "acme", "username": "alice",
                                                     "password": "Demo@123456"})[0] == 200:
                break
        except Exception:
            pass
        time.sleep(2)
    acme = login("acme", "acme_admin")["accessToken"]
    lead = login("acme", "dev_lead")["accessToken"]
    alice = login("acme", "alice")
    bob = login("acme", "bob")
    admin = login("zhiwei", "admin", ADMIN_PASSWORD)["accessToken"]
    tid = alice["user"]["tenantId"]

    # 上一轮中断可能留下了企业总额度：先恢复成默认（不限）
    call("PUT", "/api/system/quota/tenant", acme, {"monthlyLimit": None})
    ov = call("GET", "/api/system/quota/overview", acme)[1]["data"]
    check("企业总额度默认不限（产品不按套餐收费）", ov["tenant"]["unlimited"] is True, ov["tenant"])
    alice_quota = call("GET", "/api/quota", alice["accessToken"])[1]["data"]
    check("新成员个人额度默认不限（上限、剩余都是 null）",
          alice_quota["monthlyLimit"] is None and alice_quota["remaining"] is None, alice_quota)
    st, res = call("PUT", "/api/system/quota/tenant", lead, {"monthlyLimit": 1_000_000})
    check("部门负责人不能调整企业总额度 403", st == 403, (st, res))
    st, res = call("PUT", "/api/system/quota/tenant", acme, {"monthlyLimit": 20_000_000})
    ov = call("GET", "/api/system/quota/overview", acme)[1]["data"]
    check("企业管理员设置企业总额度 2000 万", st == 200 and ov["tenant"]["limit"] == 20_000_000, (st, ov["tenant"]))
    rd = node(ov["depts"], "研发中心")
    fe = node(ov["depts"], "前端组")
    be = node(ov["depts"], "后端组")

    # ------------------------------------------------ 分配规则
    st, res = call("PUT", f"/api/system/quota/depts/{rd['id']}", acme, {"monthlyLimit": 10_000})
    check("租户管理员给研发中心分配 1 万", st == 200, (st, res))
    st, res = call("PUT", f"/api/system/quota/depts/{fe['id']}", lead, {"monthlyLimit": 6_000})
    check("研发负责人在自己的子树里给前端组分配 6000", st == 200, (st, res))
    st, res = call("PUT", f"/api/system/quota/depts/{be['id']}", lead, {"monthlyLimit": 5_000})
    check("后端组再分 5000 会超出研发中心（1 万）被拒 400", st == 400, (st, res))
    st, res = call("PUT", f"/api/system/quota/depts/{rd['id']}", lead, {"monthlyLimit": 99_999})
    check("部门负责人不能给自己所在部门加额度 403", st == 403, (st, res))
    st, res = call("PUT", f"/api/system/quota/depts/{rd['id']}", acme, {"monthlyLimit": 5_000})
    check("研发中心不能低于已分给下级的 6000 被拒 400", st == 400, (st, res))
    st, res = call("PUT", "/api/system/quota/tenant", acme, {"monthlyLimit": 9_000})
    check("企业总额度不能低于已分给部门的 1 万 400", st == 400 and "10000" in res.get("message", ""), (st, res))
    lead_view = call("GET", "/api/system/quota/overview", lead)[1]["data"]
    check("研发负责人的额度页只看到研发中心子树",
          [d["name"] for d in lead_view["depts"]] == ["研发中心"] and node(lead_view["depts"], "销售部") is None,
          [d["name"] for d in lead_view["depts"]])

    # ------------------------------------------------ 多级预占（真实 Redis + Lua）
    sql(f"DELETE FROM sys_dept_usage WHERE dept_id IN ({rd['id']},{fe['id']},{be['id']}) AND period='{date.today():%Y-%m}'")
    st, res = reserve(alice["user"]["id"], tid, 5_000)
    check("alice 预占 5000（前端组 6000 以内）成功", st == 200, (st, res))
    r1 = res["data"]["reservationId"]
    st, res = reserve(alice["user"]["id"], tid, 2_000)
    check("并发再预占 2000 超出前端组 6000 被拒，提示前端组", st == 429 and "前端组" in res.get("message", ""), (st, res))
    st, res = reserve(bob["user"]["id"], tid, 5_500)
    check("bob（后端组）预占 5500 被研发中心 1 万挡住（alice 已预占 5000），提示研发中心",
          st == 429 and "研发中心" in res.get("message", ""), (st, res))
    settle(alice["user"]["id"], tid, r1, 4_200)
    usage = dict((r[0], int(r[1])) for r in sql(
        f"SELECT dept_id, used_tokens FROM sys_dept_usage WHERE period='{date.today():%Y-%m}' "
        f"AND dept_id IN ({rd['id']},{fe['id']})"))
    check("结算后用量累加到部门路径上的每一级（前端组、研发中心都 +4200）",
          usage.get(fe["id"]) == 4_200 and usage.get(rd["id"]) == 4_200, usage)
    st, res = reserve(bob["user"]["id"], tid, 5_500)
    check("alice 结算后释放了预占，bob 的 5500 现在在研发中心余量（5800）内", st == 200, (st, res))
    release(bob["user"]["id"], tid, res["data"]["reservationId"])
    ov = call("GET", "/api/system/quota/overview", acme)[1]["data"]
    check("额度页显示研发中心已用 4200 / 1 万（42%）",
          node(ov["depts"], "研发中心")["used"] == 4_200 and node(ov["depts"], "研发中心")["percent"] == 42,
          node(ov["depts"], "研发中心"))

    # ------------------------------------------------ 账单接口已删除
    st, _ = call("GET", "/api/system/bills", admin)
    check("账单接口已下线（不再按套餐计费）404", st == 404, st)
    st, _ = call("GET", "/api/system/packages", admin)
    check("套餐接口已下线 404", st == 404, st)

    # ------------------------------------------------ 清理部门分配（保留用量），再测企业总额度与个人暂停
    for d in (fe, rd):
        call("PUT", f"/api/system/quota/depts/{d['id']}", acme, {"monthlyLimit": None})
    tenant_used = call("GET", "/api/system/quota/overview", acme)[1]["data"]["tenant"]["used"]
    call("PUT", "/api/system/quota/tenant", acme, {"monthlyLimit": tenant_used + 1_000})
    st, res = reserve(bob["user"]["id"], tid, 2_000)
    check("企业总额度只剩 1000：预占 2000 被拒，提示企业总额度", st == 429 and "企业" in res.get("message", ""), (st, res))
    call("PUT", "/api/system/quota/tenant", acme, {"monthlyLimit": None})
    st, res = reserve(bob["user"]["id"], tid, 2_000)
    check("企业总额度改回不限后放行", st == 200, (st, res))
    release(bob["user"]["id"], tid, res["data"]["reservationId"])

    st, _ = call("PUT", f"/api/system/users/{bob['user']['id']}/quota", acme,
                 {"monthlyTokenLimit": 0, "storageLimitBytes": None})
    st, res = reserve(bob["user"]["id"], tid, 100)
    check("个人上限设为 0 = 暂停提问，提示已暂停", st == 429 and "暂停" in res.get("message", ""), (st, res))
    call("PUT", f"/api/system/users/{bob['user']['id']}/quota", acme, {"monthlyTokenLimit": None, "storageLimitBytes": None})
    bob_quota = call("GET", "/api/quota", bob["accessToken"])[1]["data"]
    check("恢复为不限", bob_quota["monthlyLimit"] is None, bob_quota)
    print(f"\n{len(FAILS)} failed")
    sys.exit(len(FAILS))
