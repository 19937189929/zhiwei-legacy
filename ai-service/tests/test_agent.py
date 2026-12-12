import re

import pytest

from app.core.config import Settings
from app.schemas.chat import AgentRequest
from app.services.agent import AgentService
from app.services.embedder import EmbeddingService
from app.services.index_store import IndexStore
from app.services.llm.openai_compat import OpenAICompatClient
from app.services.retrieval import RetrievalService
from app.services.runtime_config import TenantConfigStore
from app.services.tools import ToolExecutor
from app.utils.text import tokenize


class FakeJavaClient:
    """替代 JavaClient，返回固定用量数据，测试不依赖 Java 服务。"""
    async def user_usage(self, user_id: str, days: int = 7) -> dict:
        return {
            "messages": 12,
            "tokensIn": 3400,
            "tokensOut": 2600,
            "quotaLimit": 200000,
            "quotaUsed": 6000,
        }

    async def search_documents(self, keyword: str, knowledge_base_id: str | None, limit: int = 5):
        return []


async def build_agent(tmp_path):
    """在临时目录构建离线 Agent，并预置一篇差旅制度文档到知识库 100。"""
    settings = Settings(
        _env_file=None,
        data_dir=tmp_path,
        offline_stream_delay=0,
    )
    settings.ensure_dirs()
    store = IndexStore(settings.index_dir)
    embedder = EmbeddingService(settings)
    text = (
        "差旅报销需要提交出差申请单、交通票据、住宿发票和费用明细。"
        "一线城市住宿标准为每晚六百元，二线城市为四百元。"
        "报销在每月二十五日前提交，财务复核后五个工作日内打款。"
    )
    vector = (await embedder.embed([text]))[0]
    store.add_document("100", "9001", "差旅制度", [(text, tokenize(text), vector)])

    retrieval = RetrievalService(store, embedder, settings)
    java = FakeJavaClient()
    tools = ToolExecutor(retrieval, java)
    # 没有运营服务、请求也不带企业：内置默认配置（离线模式）
    agent = AgentService(settings, TenantConfigStore(None), retrieval, tools, java, OpenAICompatClient(settings))
    return agent


def collect(events):
    """拼接全部 token 事件的 delta，得到完整回答。"""
    tokens = "".join(data.get("delta", "") for name, data in events if name == "token")
    return tokens


@pytest.mark.asyncio
async def test_offline_agent_streams_answer_with_citations(tmp_path):
    """离线模式下完整走完一轮问答：产出 citations/usage/done、无 error，回答含引用编号 [1] 且 usage 有输出 token。"""
    agent = await build_agent(tmp_path)
    request = AgentRequest(
        conversation_id="c1",
        message_id="m1",
        user_id="u1",
        knowledge_base_id="100",
        question="差旅报销需要哪些材料",
        mode="QA",
        history=[],
        top_k=4,
    )

    events = [event async for event in agent.stream(request)]
    names = [name for name, _ in events]
    answer = collect(events)

    assert "citations" in names
    assert "usage" in names
    assert "done" in names
    assert "error" not in names
    citations = next(data for name, data in events if name == "citations")
    assert citations and citations[0]["title"] == "差旅制度"
    assert "报销" in answer
    assert "[1]" in answer
    usage = next(data for name, data in events if name == "usage")
    assert usage["tokensOut"] > 0
    assert usage["latencyMs"] >= 0
    # 只用了知识检索：没有引用时才算知识缺口，这里有引用，toolAnswered 也是 False
    assert usage["toolAnswered"] is False


@pytest.mark.asyncio
async def test_unbound_conversation_searches_all_readable_knowledge_bases(tmp_path):
    """没有绑定知识库：按 Java 下发的范围（可读的全部知识库）检索，照样带引用回答；范围为空就不检索。"""
    agent = await build_agent(tmp_path)
    request = AgentRequest(conversation_id="c1", message_id="m1", user_id="u1", knowledge_base_id=None,
                           knowledge_base_ids=["100", "200"], question="差旅报销需要哪些材料")

    events = [event async for event in agent.stream(request)]

    retrieval = next(data for name, data in events if name == "step" and data.get("phase") == "retrieval")
    assert "全部 2 个知识库" in retrieval["detail"]
    citations = next(data for name, data in events if name == "citations")
    assert citations and citations[0]["title"] == "差旅制度"
    assert "[1]" in collect(events)

    nothing = AgentRequest(conversation_id="c2", message_id="m2", user_id="u1", question="差旅报销需要哪些材料")
    events = [event async for event in agent.stream(nothing)]
    assert not any(name == "step" and data.get("phase") == "retrieval" for name, data in events)


@pytest.mark.asyncio
async def test_offline_agent_uses_usage_tool(tmp_path):
    """问题含"token 用量"时离线规划会调用 workspace_usage，且工具返回的数据出现在回答中。"""
    agent = await build_agent(tmp_path)
    request = AgentRequest(
        conversation_id="c2",
        message_id="m2",
        user_id="u1",
        knowledge_base_id="100",
        question="我这个月的 token 用量是多少",
        mode="QA",
        history=[],
        top_k=4,
    )

    events = [event async for event in agent.stream(request)]
    answer = collect(events)
    steps = [data for name, data in events if name == "step"]

    assert any(step.get("name") == "workspace_usage" for step in steps)
    # "这个月"按自然月计天数，具体数字随测试运行日期变化
    assert re.search(r"近 \d+ 天", answer)
    assert "6000" in answer
    # 数据来自用量工具：没有引用也不应上报知识缺口
    assert next(data for name, data in events if name == "usage")["toolAnswered"] is True
