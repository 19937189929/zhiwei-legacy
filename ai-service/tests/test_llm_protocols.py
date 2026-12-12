"""对话接口的两种协议、向量服务独立配置、在线模式的原生工具循环。网络全部由 httpx.MockTransport 模拟。"""
import json

import httpx
import pytest

from app.core.config import Settings
from app.schemas.chat import AgentRequest
from app.services.agent import AgentService
from app.services.embedder import EmbeddingService
from app.services.index_store import IndexStore
import asyncio

from app.services.llm.openai_compat import LLMError, OpenAICompatClient, ToolCall
from app.services.provider import ProviderResolver, encrypt_secret
from app.services.retrieval import RetrievalService
from app.services.runtime_config import AgentRuntimeConfig, TenantConfigStore, use_config
from app.services.tools import ToolExecutor, ToolResult

TOKEN = "test-internal-token"


def _settings(tmp_path):
    return Settings(_env_file=None, data_dir=tmp_path, internal_token=TOKEN, offline_stream_delay=0,
                    nacos_enabled=False)


def _tenant(**values):
    return AgentRuntimeConfig(tenant_id="2", **values)


def _sse(events: list[dict], done: bool = False) -> bytes:
    body = "".join(f"data: {json.dumps(event, ensure_ascii=False)}\n\n" for event in events)
    return (body + ("data: [DONE]\n\n" if done else "")).encode("utf-8")


@pytest.fixture
def transport(monkeypatch):
    """把连接池新建的 httpx.AsyncClient 换成 MockTransport；handler 由用例设置，请求记在 seen 里。"""
    state = {"handler": None, "seen": []}

    def handle(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content) if request.content else None
        state["seen"].append((request.url.path, dict(request.headers), body))
        return state["handler"](request, body)

    real = httpx.AsyncClient
    monkeypatch.setattr(httpx, "AsyncClient", lambda **kw: real(transport=httpx.MockTransport(handle), **kw))
    return state


def _relay(wire="responses", **extra):
    return _tenant(llm_base_url="https://relay.example.com/v1", llm_api_key=encrypt_secret("sk-relay", TOKEN),
                   model="gpt-x", llm_wire_api=wire, **extra)


# ---------------------------------------------------------------- Responses 协议


async def test_responses_request_follows_codex_shape_and_parses_function_calls(tmp_path, transport):
    """Responses：始终流式、系统提示词放在 input 里（不用 instructions）、工具带 strict: false；解析文本与函数调用。"""
    transport["handler"] = lambda request, body: httpx.Response(200, content=_sse([
        {"type": "response.output_text.delta", "delta": "好的"},
        {"type": "response.output_item.done",
         "item": {"type": "function_call", "name": "quota_status", "arguments": "{}", "call_id": "c1"}},
        {"type": "response.completed", "response": {"model": "gpt-x-0901", "usage": {"input_tokens": 9, "output_tokens": 3}}},
    ]))
    use_config(_relay())
    settings = _settings(tmp_path)
    llm = OpenAICompatClient(settings, ProviderResolver(settings))
    tool = {"type": "function", "function": {"name": "quota_status", "description": "查额度",
                                             "parameters": {"type": "object", "properties": {}}}}

    result = await llm.chat([{"role": "system", "content": "规则"}, {"role": "user", "content": "额度"}],
                            "gpt-x", 0.3, 0.9, tools=[tool])

    path, headers, body = transport["seen"][0]
    assert path == "/v1/responses" and headers["authorization"] == "Bearer sk-relay"
    assert body["stream"] is True and body["store"] is False and "instructions" not in body
    assert body["input"][0] == {"role": "system", "content": "规则"}
    assert body["tools"][0] == {"type": "function", "name": "quota_status", "description": "查额度",
                                "parameters": {"type": "object", "properties": {}}, "strict": False}
    assert body["parallel_tool_calls"] is False
    assert result.content == "好的" and result.model == "gpt-x-0901"
    assert [(c.name, c.arguments) for c in result.tool_calls] == [("quota_status", {})]
    assert (result.prompt_tokens, result.completion_tokens) == (9, 3)


async def test_responses_failure_event_becomes_llm_error(tmp_path, transport):
    transport["handler"] = lambda request, body: httpx.Response(200, content=_sse([
        {"type": "response.failed", "response": {"error": {"message": "quota exceeded"}}}]))
    use_config(_relay())
    settings = _settings(tmp_path)
    llm = OpenAICompatClient(settings, ProviderResolver(settings))
    with pytest.raises(LLMError, match="quota exceeded"):
        await llm.chat([{"role": "user", "content": "hi"}], "gpt-x", 0, 1)


async def test_rejected_sampling_parameters_are_dropped_and_remembered(tmp_path, transport):
    """推理模型不接受 temperature：第一次 400 后去掉采样参数重试，之后同一模型不再发。"""
    def handler(request, body):
        if "temperature" in body:
            return httpx.Response(400, json={"error": {"message": "Unsupported parameter: 'temperature'"}})
        return httpx.Response(200, content=_sse([{"type": "response.output_text.delta", "delta": "成功"},
                                                 {"type": "response.completed", "response": {}}]))

    transport["handler"] = handler
    use_config(_relay())
    settings = _settings(tmp_path)
    llm = OpenAICompatClient(settings, ProviderResolver(settings))
    assert (await llm.chat([{"role": "user", "content": "hi"}], "gpt-x", 0.3, 0.9)).content == "成功"
    assert "".join([d async for d in llm.stream([{"role": "user", "content": "hi"}], "gpt-x", 0.3, 0.9)]) == "成功"
    sent = [body for _, _, body in transport["seen"]]
    assert ["temperature" in body for body in sent] == [True, False, False]


async def test_chat_completions_streamed_tool_calls_are_assembled(tmp_path, transport):
    """Chat Completions 流式函数调用分片到达：按 index 拼出名字和参数；工具结果按协议回填。"""
    transport["handler"] = lambda request, body: httpx.Response(200, content=_sse([
        {"choices": [{"delta": {"tool_calls": [{"index": 0, "id": "call_9", "function": {"name": "document_", "arguments": '{"sta'}}]}}]},
        {"choices": [{"delta": {"tool_calls": [{"index": 0, "function": {"name": "status", "arguments": 'tus": "FAILED"}'}}]}}]},
    ], done=True))
    use_config(_relay(wire="chat"))
    settings = _settings(tmp_path)
    llm = OpenAICompatClient(settings, ProviderResolver(settings))
    messages = [{"role": "user", "content": "失败的文档"},
                {"type": "tool_calls", "calls": [ToolCall("quota_status", {}, "call_1")]},
                {"type": "tool_result", "call_id": "call_1", "content": "剩余 100"}]

    events = [event async for event in llm.agent_turn(messages, "gpt-x", 0.3, 0.9, [], "auto")]

    assert events == [("tool_call", ToolCall("document_status", {"status": "FAILED"}, "call_9"))]
    body = transport["seen"][0][2]
    assert transport["seen"][0][0] == "/v1/chat/completions" and body["stream"] is True
    assert body["messages"][1]["tool_calls"][0]["id"] == "call_1"
    assert body["messages"][2] == {"role": "tool", "tool_call_id": "call_1", "content": "剩余 100"}


# ---------------------------------------------------------------- 向量服务独立


async def test_separate_embedding_service_uses_only_its_own_key(tmp_path, transport):
    """向量单独接到别处：发往向量地址；没填向量密钥就不带认证头，绝不把对话密钥发给另一家服务。"""
    transport["handler"] = lambda request, body: httpx.Response(200, json={"data": [{"index": 0, "embedding": [3, 4]}]})
    settings = _settings(tmp_path)
    resolver = ProviderResolver(settings)
    use_config(_relay(embedding_model="bge-m3", embedding_base_url="http://host.docker.internal:11434/v1/"))

    vectors, space = await EmbeddingService(settings, resolver).embed_with_space(["你好"])

    path, headers, _ = transport["seen"][0]
    assert transport["seen"][0][1]["host"] == "host.docker.internal:11434" and path == "/v1/embeddings"
    assert "authorization" not in headers
    assert space == "remote:bge-m3" and vectors.shape == (1, 2)

    use_config(_relay(embedding_model="text-embedding-v4", embedding_base_url="https://dashscope.example.com/v1",
                      embedding_api_key=encrypt_secret("sk-dash", TOKEN)))
    await EmbeddingService(settings, resolver).embed_with_space(["你好"])
    assert transport["seen"][1][1]["authorization"] == "Bearer sk-dash"


def test_shared_embedding_service_follows_chat_key(tmp_path):
    resolver = ProviderResolver(_settings(tmp_path))
    shared = resolver.resolve("https://relay.example.com/v1", encrypt_secret("sk-relay", TOKEN), "gpt-x", "bge-m3")
    assert (shared.embedding_base_url, shared.embedding_api_key) == ("https://relay.example.com/v1", "sk-relay")
    assert shared.remote_embedding
    # 和对话共用、但对话没有密钥：不去调向量接口（否则每次检索白跑一次 401）
    assert not resolver.resolve("https://relay.example.com/v1", "", "gpt-x", "bge-m3").remote_embedding
    # 单独的向量密钥解不开：用本地向量，并给出说明
    broken = resolver.resolve("", "", "", "bge-m3", embedding_base_url="https://e.example.com/v1",
                              embedding_api_key_cipher=encrypt_secret("sk", "rotated"))
    assert not broken.remote_embedding and "向量接口密钥" in broken.embedding_key_error


# ---------------------------------------------------------------- 原生工具循环


class ScriptedLLM(OpenAICompatClient):
    """按脚本逐轮返回事件的模型客户端，记录每一轮收到的对话记录。"""

    def __init__(self, settings, turns, fail_first=False, turn_delay=0.0, stream_delay=0.0, fail_status=400):
        super().__init__(settings, ProviderResolver(settings))
        self.turns = list(turns)
        self.received = []
        self.fail_first = fail_first
        self.streamed = []
        self.planned = 0
        self.turn_delay = turn_delay
        self.stream_delay = stream_delay
        self.cancelled = False
        self.fail_status = fail_status

    async def agent_turn(self, messages, model, temperature, top_p, tools, tool_choice="auto"):
        self.received.append((list(messages), tool_choice, tools))
        if self.fail_first:
            self.fail_first = False
            raise LLMError("tools not supported", self.fail_status)
        try:
            await asyncio.sleep(self.turn_delay)
        except asyncio.CancelledError:
            self.cancelled = True
            raise
        for event in self.turns.pop(0):
            yield event

    async def stream(self, messages, model, temperature, top_p):
        self.streamed.append(messages)
        await asyncio.sleep(self.stream_delay)
        yield "规划后生成的回答"

    async def chat(self, *args, **kwargs):
        self.planned += 1
        raise LLMError("planner unavailable")


class FakeTools(ToolExecutor):
    def __init__(self):
        self.calls = []

    async def execute(self, name, arguments, **kwargs):
        self.calls.append(name)
        return ToolResult(name=name, summary="Token 剩余 150000")


def _agent(tmp_path, llm, tools=None, patience=10.0):
    settings = _settings(tmp_path)
    settings.llm_tool_patience_seconds = patience
    settings.ensure_dirs()
    store = TenantConfigStore(None)
    store._entries["2"] = type("E", (), {"config": _relay(), "expires_at": float("inf")})()
    retrieval = RetrievalService(IndexStore(settings.index_dir), EmbeddingService(settings), settings)
    return AgentService(settings, store, retrieval, tools or FakeTools(), None, llm)


def _request(question):
    return AgentRequest(conversation_id="c", message_id="m", user_id="7", tenant_id="2", question=question)


async def test_answer_comes_from_a_single_call_when_no_tool_is_needed(tmp_path):
    llm = ScriptedLLM(_settings(tmp_path), [[("text", "直接"), ("text", "回答")]])
    events = [event async for event in _agent(tmp_path, llm).stream(_request("你好"))]

    assert len(llm.received) == 1 and llm.received[0][1] == "auto"
    assert "".join(data["delta"] for name, data in events if name == "token") == "直接回答"
    assert [name for name, _ in events][-3:] == ["usage", "step", "done"]


async def test_tool_call_result_is_fed_back_and_answered_in_the_next_call(tmp_path):
    tools = FakeTools()
    llm = ScriptedLLM(_settings(tmp_path), [
        [("tool_call", ToolCall("quota_status", {}, "c1"))],
        [("text", "还剩 150000")],
    ])
    events = [event async for event in _agent(tmp_path, llm, tools).stream(_request("额度还剩多少"))]

    assert tools.calls == ["quota_status"]
    second = llm.received[1][0]
    assert second[-2] == {"type": "tool_calls", "calls": [ToolCall("quota_status", {}, "c1")]}
    assert second[-1] == {"type": "tool_result", "call_id": "c1", "content": "Token 剩余 150000"}
    tool_steps = [(d["name"], d["status"]) for n, d in events if n == "step" and d.get("phase") == "tool"]
    assert tool_steps == [("quota_status", "running"), ("quota_status", "done")]
    assert "".join(data["delta"] for name, data in events if name == "token") == "还剩 150000"


async def test_repeated_tool_gets_a_result_and_last_turn_cannot_call_tools(tmp_path):
    """同一工具重复调用也要回填结果（协议要求每个调用都有结果）；步数用完的那一轮 tool_choice=none。"""
    tools = FakeTools()
    llm = ScriptedLLM(_settings(tmp_path), [
        [("tool_call", ToolCall("quota_status", {}, "c1")), ("tool_call", ToolCall("quota_status", {}, "c2"))],
        [("text", "完成")],
    ])
    agent = _agent(tmp_path, llm, tools)
    agent._runtime._entries["2"].config = _relay(max_steps=1)
    [event async for event in agent.stream(_request("额度"))]

    assert tools.calls == ["quota_status"]
    results = [m for m in llm.received[1][0] if m.get("type") == "tool_result"]
    assert [m["call_id"] for m in results] == ["c1", "c2"] and "已经执行过" in results[1]["content"]
    assert llm.received[1][1] == "none"


async def test_provider_without_function_calling_falls_back_to_plan_then_generate(tmp_path):
    llm = ScriptedLLM(_settings(tmp_path), [], fail_first=True)
    events = [event async for event in _agent(tmp_path, llm).stream(_request("你好"))]

    assert llm.streamed, "退回规划 + 生成路径"
    assert "".join(data["delta"] for name, data in events if name == "token") == "规划后生成的回答"
    assert not any(name == "error" for name, _ in events)


async def test_no_fast_path_when_tool_turn_answers_in_time(tmp_path):
    llm = ScriptedLLM(_settings(tmp_path), [[("text", "直接回答")]], turn_delay=0.01)
    events = [e async for e in _agent(tmp_path, llm, patience=0.5).stream(_request("我的额度还剩多少？"))]
    assert not llm.streamed and "".join(d["delta"] for n, d in events if n == "token") == "直接回答"


async def test_fast_path_wins_when_tool_turn_is_stuck(tmp_path):
    """带工具的请求卡住：并行起快路径（关键词路由执行工具 + 不带工具生成），快路径先出字就用它并取消主路径。"""
    tools = FakeTools()
    llm = ScriptedLLM(_settings(tmp_path), [[("text", "很晚才来")]], turn_delay=2.0)
    events = [e async for e in _agent(tmp_path, llm, tools, patience=0.05).stream(_request("我的额度还剩多少？"))]

    assert tools.calls == ["quota_status"] and llm.planned == 0
    assert "".join(d["delta"] for n, d in events if n == "token") == "规划后生成的回答"
    assert llm.cancelled, "主路径被取消"
    assert [n for n, _ in events][-3:] == ["usage", "step", "done"]


async def test_primary_still_wins_if_it_answers_before_the_fast_path(tmp_path):
    """中转站整体拥堵时先发出的请求通常先返回：快路径已经启动，但主路径先出字，就用主路径，快路径的事件不发出。"""
    tools = FakeTools()
    llm = ScriptedLLM(_settings(tmp_path), [[("text", "主路径回答")]], turn_delay=0.1, stream_delay=1.0)
    events = [e async for e in _agent(tmp_path, llm, tools, patience=0.05).stream(_request("我的额度还剩多少？"))]

    assert "".join(d["delta"] for n, d in events if n == "token") == "主路径回答"
    assert not any(n == "step" and d.get("name") == "quota_status" for n, d in events)


async def test_rate_limit_is_reported_without_extra_requests(tmp_path):
    """中转站限流（429）：换一种请求也一样，不回退到规划 + 生成，直接报错，只发一次请求。"""
    llm = ScriptedLLM(_settings(tmp_path), [], fail_first=True, fail_status=429)
    events = [e async for e in _agent(tmp_path, llm).stream(_request("你好"))]

    assert len(llm.received) == 1 and not llm.streamed and llm.planned == 0
    assert [n for n, _ in events][-1] == "error"


async def test_rate_limit_message_is_readable(tmp_path, transport):
    transport["handler"] = lambda request, body: httpx.Response(429, json={"error": "slow down"})
    use_config(_relay())
    settings = _settings(tmp_path)
    llm = OpenAICompatClient(settings, ProviderResolver(settings))
    with pytest.raises(LLMError, match="限流") as caught:
        await llm.chat([{"role": "user", "content": "hi"}], "gpt-x", 0, 1)
    assert caught.value.status == 429 and not caught.value.unsupported


async def test_embedding_batch_shrinks_when_the_service_rejects_it(tmp_path, transport):
    """阿里云百炼 text-embedding-v4 一次最多 10 条：32 条一批被拒（400）就缩到 10 条，并记住，之后直接按 10 条发。"""
    def handler(request, body):
        if len(body["input"]) > 10:
            return httpx.Response(400, json={"code": "InvalidParameter", "message": "batch size is invalid"})
        return httpx.Response(200, json={"data": [{"index": i, "embedding": [1.0, 0.0]} for i in range(len(body["input"]))]})

    transport["handler"] = handler
    settings = _settings(tmp_path)
    use_config(_relay(embedding_model="text-embedding-v4", embedding_base_url="https://dashscope.example.com/v1",
                      embedding_api_key=encrypt_secret("sk-dash", TOKEN)))
    embedder = EmbeddingService(settings, ProviderResolver(settings))

    vectors, space = await embedder.embed_with_space([f"片段{i}" for i in range(25)])
    assert vectors.shape == (25, 2) and space == "remote:text-embedding-v4"
    assert [len(body["input"]) for _, _, body in transport["seen"]] == [25, 10, 10, 5]

    transport["seen"].clear()
    await embedder.embed_with_space([f"片段{i}" for i in range(12)])
    assert [len(body["input"]) for _, _, body in transport["seen"]] == [10, 2]

