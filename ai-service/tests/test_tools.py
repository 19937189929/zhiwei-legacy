"""工具注册表、离线意图路由、参数抽取、规划器 function calling，以及多意图问题的端到端执行。"""
import asyncio
import datetime as dt

import pytest

from app.core.config import Settings
from app.schemas.chat import AgentRequest
from app.services import intent
from app.services.agent import AgentService, _extractive_answer
from app.services.embedder import EmbeddingService
from app.services.index_store import IndexStore
from app.services.llm.openai_compat import ChatResult, LLMError, ToolCall
from app.services.llm.planner import ToolPlanner, route_offline
from app.services.prompts import PLANNER_SYSTEM_PROMPT, build_planner_prompt
from app.services.retrieval import RetrievalService
from app.services.runtime_config import AgentRuntimeConfig, TenantConfigStore
from app.services.tools import SUPPORTED_TOOLS, TOOL_REGISTRY, ToolExecutor, ToolTimeoutError

ALL = list(TOOL_REGISTRY)


class FakeJava:
    """记录调用参数的假 JavaClient，返回 Java 内部接口约定的 data 结构。"""

    def __init__(self):
        self.calls = []

    async def user_usage(self, user_id, days=7):
        self.calls.append(("user_usage", user_id, days))
        return {"messages": 3, "tokensIn": 100, "tokensOut": 50, "quotaLimit": 1000, "quotaUsed": 150,
                "recent": [{"date": "2026-12-01", "messages": 1, "tokens": 20},
                           {"date": "2026-12-02", "messages": 2, "tokens": 130}]}

    async def user_quota(self, user_id):
        self.calls.append(("user_quota", user_id))
        return {"userId": user_id, "period": "2026-12", "monthlyLimit": 200000, "usedTokens": 50000,
                "storageLimitBytes": 100 * 1024 * 1024, "usedStorageBytes": 25 * 1024 * 1024}

    async def list_documents(self, user_id, status=None, keyword=None, limit=10):
        self.calls.append(("list_documents", user_id, status, keyword, limit))
        return [{"id": "1", "title": "报销制度", "knowledgeBaseName": "财务", "status": "FAILED",
                 "errorMessage": "PDF 已加密", "chunkCount": 0, "citeCount": 0, "negCount": 0,
                 "createdAt": "2026-12-01T10:00:00"}]

    async def list_knowledge_bases(self, user_id):
        self.calls.append(("list_knowledge_bases", user_id))
        return [{"id": "1", "name": "财务", "documentCount": 4, "readyDocuments": 3, "mine": True,
                 "visibility": "PRIVATE"},
                {"id": "2", "name": "研发规范", "documentCount": 2, "readyDocuments": 2, "mine": False,
                 "visibility": "DEPT"}]

    async def recent_conversations(self, user_id, limit=5):
        self.calls.append(("recent_conversations", user_id, limit))
        return [{"id": "9", "title": "差旅标准", "kbId": "1", "mode": "QA", "messageCount": 6,
                 "lastMessageAt": "2026-12-02T09:30:00", "archived": False}]

    async def unread_notifications(self, user_id, limit=5):
        self.calls.append(("unread_notifications", user_id, limit))
        return {"unread": 2, "items": [{"id": "1", "type": "INGEST", "title": "文档解析完成",
                                        "content": "", "createdAt": "2026-12-03T08:00:00"}]}

    async def login_history(self, user_id, limit=5):
        self.calls.append(("login_history", user_id, limit))
        return [{"id": "1", "success": True, "reason": None, "ip": "10.0.0.1", "createdAt": "2026-12-03T08:00:00"},
                {"id": "2", "success": False, "reason": "密码错误", "ip": "8.8.8.8",
                 "createdAt": "2026-12-02T23:10:00"}]

    async def search_documents(self, keyword, knowledge_base_id, limit=5, owner_id=None):
        self.calls.append(("search_documents", keyword, knowledge_base_id, limit, owner_id))
        return [{"title": "员工手册"}]


def executor(java=None, timeout=5.0):
    return ToolExecutor(retrieval=None, java=java or FakeJava(), timeout_seconds=timeout)


# ---------------------------------------------------------------------- 参数抽取

@pytest.mark.parametrize("question, days", [
    ("近3天用了多少", 3),
    ("最近一周的用量", 7),
    ("最近两周消耗", 14),
    ("过去十天", 10),
    ("最近二十五天", 25),
    ("近一个月", 30),
    ("最近 100 天", 30),
    ("今天用了多少", 1),
    ("用量多少", 7),
])
def test_parse_days(question, days):
    assert intent.parse_days(question) == days


def test_parse_days_this_month_counts_from_first_day():
    assert intent.parse_days("本月用量", today=dt.date(2026, 12, 18)) == 18
    assert intent.parse_days("这个月用了多少", today=dt.date(2026, 12, 3)) == 3


@pytest.mark.parametrize("question, status", [
    ("哪些文档解析失败了", "FAILED"),
    ("有没有没解析成功的文档", "FAILED"),
    ("还在排队的文档", "PENDING"),
    ("正在解析中的文件", "PROCESSING"),
    ("解析完成的文档有哪些", "READY"),
    ("我的文档状态", None),
])
def test_parse_status(question, status):
    assert intent.parse_status(question) == status


def test_parse_limit_and_keyword():
    assert intent.parse_limit("最近3条通知") == 3
    assert intent.parse_limit("最近十条登录记录") == 10
    assert intent.parse_limit("有新通知吗") == 5
    assert intent.parse_doc_keyword("帮我找《员工手册 2026》") == "员工手册 2026"
    assert intent.parse_doc_keyword("哪份文档提到了“差旅标准”") == "差旅标准"
    assert intent.cn_number("二十五") == 25 and intent.cn_number("两") == 2 and intent.cn_number("十") == 10


# ---------------------------------------------------------------------- 离线路由

def run_route(question, available=ALL, has_kb=True, has_context=False, steps=6):
    executed = []
    for _ in range(steps):
        action = route_offline(question, available, executed, has_context, has_kb)
        if not action:
            break
        executed.append(action["tool"])
        yield action


def test_multi_intent_question_runs_both_tools_in_order():
    actions = list(run_route("我的额度还剩多少？最近有哪些文档解析失败？"))
    assert [a["tool"] for a in actions] == ["quota_status", "document_status"]
    assert actions[1]["arguments"]["status"] == "FAILED"


@pytest.mark.parametrize("question, tool", [
    ("最近两周用了多少 token", "workspace_usage"),
    ("我的知识库有哪些", "list_knowledge_bases"),
    ("我最近问过哪些问题", "recent_conversations"),
    ("有没有未读通知", "unread_notifications"),
    ("最近有异地登录吗", "login_history"),
    ("帮我找《员工手册》", "document_lookup"),
    ("存储空间还够吗", "quota_status"),
])
def test_single_intents(question, tool):
    assert [a["tool"] for a in run_route(question)] == [tool]


def test_usage_days_and_lookup_keyword_extracted():
    assert next(run_route("最近两周用了多少 token"))["arguments"] == {"days": 14}
    assert next(run_route("帮我找《员工手册》"))["arguments"] == {"keyword": "员工手册"}


def test_time_hint_alone_does_not_trigger_usage():
    tools = [a["tool"] for a in run_route("最近一周有哪些文档还在排队")]
    assert tools == ["document_status"]


def test_knowledge_search_only_as_fallback():
    assert [a["tool"] for a in run_route("差旅报销需要哪些材料")] == ["knowledge_search"]
    assert list(run_route("差旅报销需要哪些材料", has_kb=False)) == []
    assert list(run_route("差旅报销需要哪些材料", has_context=True)) == []
    assert [a["tool"] for a in run_route("我的额度还剩多少")] == ["quota_status"]


def test_router_respects_enabled_tools():
    assert list(run_route("我的额度还剩多少", available=["workspace_usage"], has_kb=False)) == []


# ---------------------------------------------------------------------- 注册表与提示词

def test_registry_drives_supported_tools_prompt_and_defaults():
    assert SUPPORTED_TOOLS == set(TOOL_REGISTRY) == {
        "knowledge_search", "document_lookup", "workspace_usage", "quota_status", "list_knowledge_bases",
        "document_status", "recent_conversations", "unread_notifications", "login_history"}
    for spec in TOOL_REGISTRY.values():
        assert f"- {spec.name}（{spec.label}）" in PLANNER_SYSTEM_PROMPT
        assert spec.parameters["type"] == "object"
        # 安全边界：任何工具的参数里都不允许出现用户 ID
        assert not {"userId", "user_id", "ownerId"} & set(spec.parameters.get("properties", {}))
        schema = spec.function_schema()
        assert schema["type"] == "function" and schema["function"]["name"] == spec.name
    assert list(AgentRuntimeConfig().enabled_tools) == list(TOOL_REGISTRY)

    partial = build_planner_prompt([TOOL_REGISTRY["quota_status"]])
    assert "quota_status" in partial and "login_history" not in partial
    assert '"days": 7' in build_planner_prompt([TOOL_REGISTRY["workspace_usage"]])


# ---------------------------------------------------------------------- 处理函数

async def test_quota_status_summary_has_remaining_tokens_and_mb():
    java = FakeJava()
    result = await executor(java).execute("quota_status", {"userId": "999"}, kb_id=None, user_id="7", top_k=4)
    assert java.calls == [("user_quota", "7")]       # 模型给的 userId 被忽略
    assert "剩余 150000" in result.summary
    assert "剩余 75.0 MB" in result.summary


async def test_document_lookup_passes_owner_id_from_request():
    java = FakeJava()
    result = await executor(java).execute("document_lookup", {"keyword": "手册", "ownerId": "1"},
                                          kb_id="5", user_id="7", top_k=4)
    assert java.calls == [("search_documents", "手册", "5", 5, "7")]
    assert "《员工手册》" in result.summary


async def test_document_status_and_other_handlers():
    java = FakeJava()
    ex = executor(java)
    result = await ex.execute("document_status", {"status": "failed"}, kb_id=None, user_id="7", top_k=4)
    assert java.calls[-1] == ("list_documents", "7", "FAILED", None, 10)
    assert "解析失败" in result.summary and "PDF 已加密" in result.summary

    await ex.execute("document_status", {"status": "BOGUS"}, kb_id=None, user_id="7", top_k=4)
    assert java.calls[-1][2] is None

    usage = await ex.execute("workspace_usage", {"days": 99}, kb_id=None, user_id="7", top_k=4)
    assert java.calls[-1] == ("user_usage", "7", 30)
    assert "2026-12-02" in usage.summary

    bases = await ex.execute("list_knowledge_bases", {}, kb_id=None, user_id="7", top_k=4)
    assert "《财务》" in bases.summary
    # 同事共享的库要单独说明来源，不能说成"你创建的"
    assert "你创建的知识库共 1 个" in bases.summary and "同事共享给你的知识库共 1 个" in bases.summary
    assert "《研发规范》" in bases.summary and "部门共享" in bases.summary
    conversations = await ex.execute("recent_conversations", {"limit": 3}, kb_id=None, user_id="7", top_k=4)
    assert "差旅标准" in conversations.summary and java.calls[-1][2] == 3
    notes = await ex.execute("unread_notifications", {}, kb_id=None, user_id="7", top_k=4)
    assert "2 条未读" in notes.summary
    logins = await ex.execute("login_history", {}, kb_id=None, user_id="7", top_k=4)
    assert "1 次失败" in logins.summary and "8.8.8.8" in logins.summary and "密码错误" in logins.summary


async def test_tool_timeout():
    class SlowJava(FakeJava):
        async def user_quota(self, user_id):
            await asyncio.sleep(1)

    with pytest.raises(ToolTimeoutError, match="超时"):
        await executor(SlowJava(), timeout=0.01).execute("quota_status", {}, kb_id=None, user_id="7", top_k=4)


async def test_unknown_tool_raises():
    with pytest.raises(ValueError):
        await executor().execute("drop_database", {}, kb_id=None, user_id="7", top_k=4)


# ---------------------------------------------------------------------- 在线规划

class FakeLLM:
    available = True

    def __init__(self, result=None, error=None):
        self.result = result
        self.error = error
        self.calls = []

    async def chat(self, messages, model, temperature, top_p, max_tokens=512, tools=None):
        self.calls.append(tools)
        if self.error:
            raise self.error
        return self.result


async def test_planner_uses_function_calls_and_queues_parallel_calls():
    llm = FakeLLM(ChatResult("", tool_calls=[ToolCall("quota_status", {}),
                                             ToolCall("not_enabled", {}),
                                             ToolCall("document_status", {"status": "FAILED"})]))
    planner = ToolPlanner(llm, "m")
    first = await planner.next_action("q", ["quota_status", "document_status"], [], False, [])
    assert first == {"tool": "quota_status", "arguments": {}}
    names = {tool["function"]["name"] for tool in llm.calls[0]}
    assert names == {"quota_status", "document_status"}
    second = await planner.next_action("q", ["quota_status", "document_status"], ["quota_status"], False, [])
    assert second == {"tool": "document_status", "arguments": {"status": "FAILED"}}
    assert len(llm.calls) == 1                      # 第二步直接用缓存的并行调用


async def test_planner_falls_back_to_json_line_then_offline():
    llm = FakeLLM(ChatResult('{"tool": "login_history", "arguments": {"limit": 3}}'))
    action = await ToolPlanner(llm, "m").next_action("q", ["login_history"], [], False, [])
    assert action == {"tool": "login_history", "arguments": {"limit": 3}}

    llm = FakeLLM(ChatResult('{"tool": null}'))
    assert await ToolPlanner(llm, "m").next_action("q", ["login_history"], [], False, []) is None

    llm = FakeLLM(error=LLMError("boom"))
    action = await ToolPlanner(llm, "m").next_action("我的额度还剩多少", ALL, [], False, [])
    assert action["tool"] == "quota_status"


def test_parse_tool_calls_accepts_string_or_object_arguments():
    from app.services.llm.openai_compat import _parse_tool_calls
    calls = _parse_tool_calls([
        {"type": "function", "function": {"name": "workspace_usage", "arguments": '{"days": 3}'}},
        {"type": "function", "function": {"name": "quota_status", "arguments": {}}},
        {"type": "function", "function": {"name": "login_history", "arguments": "not json"}},
        {"type": "function", "function": {}},
    ])
    assert [(c.name, c.arguments) for c in calls] == [
        ("workspace_usage", {"days": 3}), ("quota_status", {}), ("login_history", {})]


# ---------------------------------------------------------------------- 端到端

async def test_agent_executes_both_tools_and_answers_with_account_data(tmp_path):
    settings = Settings(_env_file=None, data_dir=tmp_path, offline_stream_delay=0, nacos_enabled=False)
    settings.ensure_dirs()
    retrieval = RetrievalService(IndexStore(settings.index_dir), EmbeddingService(settings), settings)
    java = FakeJava()
    from app.services.llm.openai_compat import OpenAICompatClient
    agent = AgentService(settings, TenantConfigStore(None), retrieval,
                         ToolExecutor(retrieval, java), java, OpenAICompatClient(settings))
    request = AgentRequest(conversation_id="c", message_id="m", user_id="7", knowledge_base_id=None,
                           question="我的额度还剩多少？最近有哪些文档解析失败？")
    events = [event async for event in agent.stream(request)]
    steps = [data for name, data in events if name == "step" and data.get("phase") == "tool"]
    assert [(s["name"], s["status"]) for s in steps] == [
        ("quota_status", "running"), ("quota_status", "done"),
        ("document_status", "running"), ("document_status", "done")]
    assert steps[0]["detail"] == "查询额度与存储空间"
    answer = "".join(data["delta"] for name, data in events if name == "token")
    assert answer.startswith("根据你的账户数据：\n- ")
    assert "剩余 150000" in answer and "PDF 已加密" in answer
    assert next(data for name, data in events if name == "citations") == []


def test_extractive_answer_without_notes_unchanged():
    assert "没有检索到" in _extractive_answer("问题", [], [], "QA")


def test_offline_router_does_not_repeat_the_same_search():
    # Agent 已经用原问题检索过（哪怕 0 命中）：离线没有改写能力，不再触发一次同样的检索
    assert list(run_route("差旅报销需要哪些材料", has_context=False)) != []
    assert [a["tool"] for a in (route_offline("差旅报销需要哪些材料", ALL, [], False, True, True),) if a] == []


async def test_empty_knowledge_base_answer_is_not_presented_as_account_data(tmp_path):
    settings = Settings(_env_file=None, data_dir=tmp_path, offline_stream_delay=0, nacos_enabled=False)
    settings.ensure_dirs()
    retrieval = RetrievalService(IndexStore(settings.index_dir), EmbeddingService(settings), settings)
    java = FakeJava()
    from app.services.llm.openai_compat import OpenAICompatClient
    agent = AgentService(settings, TenantConfigStore(None), retrieval,
                         ToolExecutor(retrieval, java), java, OpenAICompatClient(settings))
    request = AgentRequest(conversation_id="c", message_id="m", user_id="7", knowledge_base_id="42",
                           question="年假有多少天？")
    events = [event async for event in agent.stream(request)]
    tool_steps = [data for name, data in events if name == "step" and data.get("phase") == "tool"]
    assert tool_steps == []
    answer = "".join(data["delta"] for name, data in events if name == "token")
    assert "账户数据" not in answer and "命中" not in answer
    assert "没有检索到" in answer
