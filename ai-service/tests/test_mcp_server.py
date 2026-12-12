"""MCP 端点：令牌鉴权、身份透传、知识库权限与密级排除、工具声明。

用假的 JavaClient 代替真实的 Java 服务，经 httpx.ASGITransport 走完整的 MCP 协议（initialize -> tools/list -> tools/call）。
"""
import json
from contextlib import asynccontextmanager

import httpx
import pytest
from starlette.applications import Starlette
from starlette.routing import Route

from app.core.identity import identity_headers
from app.mcp_server import McpService, TokenVerifier, tool_definitions
from app.services.java_client import JavaServiceError
from app.services.retrieval import RetrievedChunk
from app.services.tools import ToolExecutor

GOOD = "zw_pat_good"
HEADERS = {"Accept": "application/json, text/event-stream", "Content-Type": "application/json"}


class FakeJava:
    """只实现 MCP 链路会用到的接口，并记录每次调用时的身份头。"""

    def __init__(self):
        self.verify_calls = 0
        self.seen_identity = []

    async def verify_api_token(self, token):
        self.verify_calls += 1
        if token != GOOD:
            raise JavaServiceError("访问令牌无效")
        return {"userId": "11", "tenantId": "2", "username": "li_na", "displayName": "李娜"}

    async def restricted_documents(self, kb_id, user_id):
        self.seen_identity.append(identity_headers())
        if kb_id == "other-tenant":
            raise JavaServiceError("Java 服务返回 403: 无权访问该知识库")
        return {"excluded": ["secret-doc"], "confidential": []}

    async def search_scope(self, user_id):
        self.seen_identity.append(identity_headers())
        return {"knowledgeBaseIds": ["1", "5"], "excluded": ["secret-doc"], "confidential": []}

    async def list_knowledge_bases(self, user_id):
        self.seen_identity.append(identity_headers())
        return [{"id": "1", "name": "员工手册", "documentCount": 3, "readyDocuments": 3, "mine": True}]


class FakeRetrieval:
    def __init__(self):
        self.calls = []

    async def search(self, kb_ids, query, top_k=None, exclude=None):
        self.calls.append((kb_ids, query, exclude))
        return [RetrievedChunk("c1", "public-doc", "员工手册", "年假 5 天。", 1.2)]


@asynccontextmanager
async def mcp_client():
    """不用 async fixture：pytest-asyncio 会在不同任务里执行 fixture 的 setup 与 teardown，
    而 MCP SDK 的任务组要求在同一个任务里进出。"""
    java, retrieval = FakeJava(), FakeRetrieval()
    service = McpService(ToolExecutor(retrieval, java), java)
    app = Starlette(routes=[Route("/mcp", endpoint=service, methods=["GET", "POST", "DELETE"])])
    async with service.run():
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as http:
            yield http, java, retrieval


async def rpc(http, method, params=None, token=GOOD, rpc_id=1):
    headers = {**HEADERS, "MCP-Protocol-Version": "2025-06-18"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    body = {"jsonrpc": "2.0", "id": rpc_id, "method": method}
    if params is not None:
        body["params"] = params
    return await http.post("/mcp", headers=headers, json=body)


async def test_rejects_missing_and_invalid_token():
    async with mcp_client() as (http, _, _):
        assert (await rpc(http, "tools/list", token=None)).status_code == 401
        response = await rpc(http, "tools/list", token="zw_pat_wrong")
        assert response.status_code == 401
        assert "访问令牌" in response.json()["error"]


async def test_initialize_and_list_tools():
    async with mcp_client() as (http, _, _):
        init = await rpc(http, "initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                                              "clientInfo": {"name": "test", "version": "1"}})
        assert init.status_code == 200
        assert init.json()["result"]["serverInfo"]["name"] == "zhiwei-knowledge"
        tools = (await rpc(http, "tools/list", rpc_id=2)).json()["result"]["tools"]
        names = {tool["name"] for tool in tools}
        assert {"knowledge_search", "list_knowledge_bases", "quota_status"} <= names
        search = next(tool for tool in tools if tool["name"] == "knowledge_search")
        # 知识库可选：不指定就检索可读的全部知识库
        assert "knowledge_base_id" in search["inputSchema"]["properties"]
        assert "knowledge_base_id" not in search["inputSchema"].get("required", [])


async def test_search_excludes_restricted_documents_and_carries_identity():
    async with mcp_client() as (http, java, retrieval):
        response = await rpc(http, "tools/call", {"name": "knowledge_search",
                                                  "arguments": {"query": "年假", "knowledge_base_id": "1",
                                                                "userId": "999"}})
        result = response.json()["result"]
        assert result["isError"] is False
        assert "年假 5 天" in result["content"][0]["text"]
        assert result["structuredContent"]["chunks"][0]["documentId"] == "public-doc"
        # 密级排除来自 Java，检索时传给了召回层
        assert retrieval.calls == [(("1",), "年假", frozenset({"secret-doc"}))]
        # 回调 Java 时带的是令牌主人的身份，模型给的 userId 被忽略
        assert java.seen_identity[0] == {"X-Tenant-Id": "2", "X-User-Id": "11"}


async def test_search_without_knowledge_base_covers_all_readable_ones():
    async with mcp_client() as (http, _, retrieval):
        result = (await rpc(http, "tools/call", {"name": "knowledge_search",
                                                 "arguments": {"query": "年假"}})).json()["result"]
        assert result["isError"] is False
        # 范围和排除列表都来自 Java 的 search-scope，与网页端没有绑定知识库的会话一致
        assert retrieval.calls == [(("1", "5"), "年假", frozenset({"secret-doc"}))]


async def test_search_respects_knowledge_base_access():
    async with mcp_client() as (http, _, retrieval):
        denied = (await rpc(http, "tools/call", {"name": "knowledge_search",
                                                 "arguments": {"query": "年假", "knowledge_base_id": "other-tenant"}},
                            rpc_id=2)).json()
        assert denied["result"]["isError"] is True
        assert "403" in denied["result"]["content"][0]["text"]
        assert retrieval.calls == []


async def test_non_retrieval_tool_uses_token_owner():
    async with mcp_client() as (http, java, _):
        result = (await rpc(http, "tools/call", {"name": "list_knowledge_bases", "arguments": {}})).json()["result"]
        assert "员工手册" in result["content"][0]["text"]
        assert java.seen_identity == [{"X-Tenant-Id": "2", "X-User-Id": "11"}]


async def test_verifier_caches_success_only():
    java = FakeJava()
    now = [0.0]
    verifier = TokenVerifier(java, clock=lambda: now[0])
    await verifier.verify(GOOD)
    await verifier.verify(GOOD)
    assert java.verify_calls == 1
    now[0] = 61
    await verifier.verify(GOOD)
    assert java.verify_calls == 2
    for _ in range(2):
        with pytest.raises(Exception):
            await verifier.verify("zw_pat_wrong")
    assert java.verify_calls == 4


def test_all_tools_are_read_only_and_schemas_are_json():
    for tool in tool_definitions():
        assert tool.annotations.read_only_hint is True
        json.dumps(tool.input_schema)
