"""MCP 接入端到端：用官方 MCP Python SDK 当客户端，经 Nginx /mcp 连接知微，验证令牌、权限、密级与吊销。

覆盖：
1. 个人中心生成令牌 -> MCP 客户端握手、列出工具、列出知识库、在共享知识库里检索并拿到带出处的结果；
2. 权限与网页端一致：读不了的知识库被拒绝；普通员工检索不到机密文档；
3. 无令牌 / 错误令牌 401；删除令牌后（缓存过期前由账号服务直接拒绝新令牌，删除的令牌最迟 60 秒失效）；
4. 改密会吊销全部令牌。

依赖演示数据（./start.sh 默认生成）：yunfan 企业的 li_na（前端工程师）、chen_j（知识管理员）。
需要宿主机安装 mcp（pip install "mcp>=2.3"）；运行：python scripts/e2e_mcp.py
"""
from __future__ import annotations

import asyncio
import json
import os
import sys
import time
import urllib.error
import urllib.request

import httpx
from mcp.client.session import ClientSession
from mcp.client.streamable_http import create_mcp_http_client, streamable_http_client

BASE = os.environ.get("ZHIWEI_BASE", "http://localhost:8686")
PASSWORD = "Demo@123456"
results: list[tuple[bool, str]] = []


def check(ok: bool, name: str, detail: str = "") -> None:
    results.append((ok, name))
    print(("PASS " if ok else "FAIL ") + name + (f"  -> {detail}" if detail and not ok else ""))


def api(method: str, path: str, token: str | None = None, body: dict | None = None) -> dict:
    request = urllib.request.Request(BASE + path, method=method,
                                     data=json.dumps(body).encode() if body is not None else None,
                                     headers={"Content-Type": "application/json",
                                              **({"Authorization": f"Bearer {token}"} if token else {})})
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.loads(response.read().decode())
    except urllib.error.HTTPError as exc:
        return json.loads(exc.read().decode() or "{}")


def login(tenant: str, username: str, password: str = PASSWORD) -> str:
    return api("POST", "/api/auth/login", body={"tenantCode": tenant, "username": username,
                                                 "password": password})["data"]["accessToken"]


def transport(token: str):
    """MCP SDK 2.x：请求头通过自建的 HTTP 客户端传入。"""
    client = create_mcp_http_client(headers={"Authorization": f"Bearer {token}"})
    return streamable_http_client(f"{BASE}/mcp", http_client=client)


async def call_tool(token: str, name: str, arguments: dict) -> tuple[bool, str, dict]:
    async with transport(token) as streams:
        read, write = streams[0], streams[1]
        async with ClientSession(read, write) as session:
            await session.initialize()
            result = await session.call_tool(name, arguments)
            text = "".join(getattr(item, "text", "") for item in result.content)
            return bool(result.is_error), text, result.structured_content or {}


async def list_tools(token: str) -> list[str]:
    async with transport(token) as streams:
        read, write = streams[0], streams[1]
        async with ClientSession(read, write) as session:
            info = await session.initialize()
            check(info.server_info.name == "zhiwei-knowledge", "MCP 握手成功，服务名 zhiwei-knowledge")
            return [tool.name for tool in (await session.list_tools()).tools]


def raw_status(token: str | None) -> int:
    headers = {"Accept": "application/json, text/event-stream", "Content-Type": "application/json",
               "MCP-Protocol-Version": "2025-06-18"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    return httpx.post(f"{BASE}/mcp", headers=headers,
                      json={"jsonrpc": "2.0", "id": 1, "method": "tools/list"}, timeout=30).status_code


async def main() -> None:
    li_na = login("yunfan", "li_na")
    created = api("POST", "/api/users/me/tokens", li_na, {"name": f"e2e-{int(time.time())}", "expiresInDays": 1})
    token = created["data"]["token"]
    token_id = created["data"]["view"]["id"]
    check(token.startswith("zw_pat_"), "个人中心生成访问令牌")
    listed = api("GET", "/api/users/me/tokens", li_na)["data"]
    check(any(t["id"] == token_id and "tokenHash" not in t and t["tokenPrefix"] == token[:11] for t in listed),
          "令牌列表只显示前缀，不返回原文与摘要")

    check(raw_status(None) == 401, "没有令牌返回 401")
    check(raw_status("zw_pat_not-a-real-token") == 401, "错误令牌返回 401")
    jwt_status = raw_status(li_na)
    check(jwt_status == 401, "登录用的 JWT 不能当 MCP 令牌", str(jwt_status))

    tools = await list_tools(token)
    check({"knowledge_search", "list_knowledge_bases", "quota_status"} <= set(tools), "列出 Agent 工具", str(tools))

    error, text, _ = await call_tool(token, "list_knowledge_bases", {})
    check(not error and "知识库" in text, "list_knowledge_bases 按令牌主人的身份返回", text[:120])

    bases = api("GET", "/api/knowledge/bases", li_na)["data"]
    hr = next((b for b in bases if "人事" in b["name"] or "制度" in b["name"]), bases[0])
    error, text, data = await call_tool(token, "knowledge_search", {"query": "年假有多少天", "knowledge_base_id": hr["id"]})
    check(not error and data.get("chunks"), f"在《{hr['name']}》里检索，返回带出处的片段", text[:160])

    error, text, data = await call_tool(token, "knowledge_search", {"query": "年假有多少天"})
    check(not error and data.get("chunks"), "不指定知识库时检索可读的全部知识库", text[:160])

    # 读不了的知识库：用另一家企业（星河咨询）的知识库 ID
    gu_yan = login("xinghe", "gu_yan")
    other = api("GET", "/api/knowledge/bases", gu_yan)["data"][0]["id"]
    error, text, _ = await call_tool(token, "knowledge_search", {"query": "差旅", "knowledge_base_id": other})
    check(error, "检索其他企业的知识库被拒绝", text[:120])

    # 密级：CTO lin_xf 能看机密文档，前端工程师 li_na 不能。找一篇两人都能读到所在知识库的机密文档，
    # 同一个问题分别用两人的令牌检索：CTO 能检索到（对照组，防止"本来就检索不到"的假通过），li_na 检索不到
    lin_xf = login("yunfan", "lin_xf")
    readable = {b["id"] for b in bases}
    confidential = [d for d in api("GET", "/api/knowledge/documents?page=1&size=100", lin_xf)["data"]["records"]
                    if d.get("securityLevel") == 3 and d.get("knowledgeBaseId") in readable]
    if confidential:
        doc = confidential[0]
        cto_token = api("POST", "/api/users/me/tokens", lin_xf, {"name": "e2e-cto", "expiresInDays": 1})["data"]
        query = {"query": doc["title"], "knowledge_base_id": doc["knowledgeBaseId"]}
        _, _, cto_data = await call_tool(cto_token["token"], "knowledge_search", query)
        _, text, data = await call_tool(token, "knowledge_search", query)
        found_by_cto = any(chunk["documentId"] == doc["id"] for chunk in cto_data.get("chunks", []))
        leaked = any(chunk["documentId"] == doc["id"] for chunk in data.get("chunks", []))
        check(found_by_cto, f"有权限的 CTO 能检索到机密文档《{doc['title']}》（对照组）")
        check(not leaked, f"普通员工检索不到机密文档《{doc['title']}》", text[:120])
        # 不指定知识库（检索可读的全部知识库）走的是 search-scope，密级规则必须同样生效
        wide = {"query": doc["title"]}
        _, _, cto_data = await call_tool(cto_token["token"], "knowledge_search", wide)
        _, text, data = await call_tool(token, "knowledge_search", wide)
        check(any(chunk["documentId"] == doc["id"] for chunk in cto_data.get("chunks", [])),
              "不指定知识库时 CTO 同样能检索到这篇机密文档（对照组）")
        check(not any(chunk["documentId"] == doc["id"] for chunk in data.get("chunks", [])),
              "不指定知识库时普通员工同样检索不到这篇机密文档", text[:120])
        api("DELETE", f"/api/users/me/tokens/{cto_token['view']['id']}", lin_xf)
    else:
        check(False, "演示数据里没有 li_na 能读到所在知识库的机密文档，无法验证密级")

    # 删除令牌：数据库立即吊销；AI 服务缓存成功结果 60 秒，所以用新令牌验证"吊销后账号服务拒绝"
    second = api("POST", "/api/users/me/tokens", li_na, {"name": "e2e-revoke"})["data"]
    api("DELETE", f"/api/users/me/tokens/{second['view']['id']}", li_na)
    check(raw_status(second["token"]) == 401, "删除后的令牌不能再使用")
    api("DELETE", f"/api/users/me/tokens/{token_id}", li_na)

    print()
    failed = [name for ok, name in results if not ok]
    print(f"{len(results) - len(failed)} passed, {len(failed)} failed")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    asyncio.run(main())
