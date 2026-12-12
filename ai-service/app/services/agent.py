"""Agent 主流程：检索 -> 工具循环 -> 生成 -> 记账，产出 SSE 事件序列。

链路位置：``/v1/agent/stream`` 调用 ``AgentService.stream``，每个 ``(event, data)`` 被编码成一帧 SSE，
由 Java ChatService 转发给浏览器并据此落库、扣配额。

事件协议（data 均为 JSON）：
- ``step``：``{"phase": "retrieval|tool|answer", "status": "running|done|error", "detail": str, "name"?: 工具名}``，
  前端展示执行过程；
- ``citations``：``[{"documentId", "title", "snippet", "score"}]``，对应 Java ``Citation``，
  数组下标 + 1 即回答中的 ``[n]``；
- ``token``：``{"delta": str}``，回答增量，Java 拼接后存入 ``chat_message``；
- ``usage``：``{"tokensIn", "tokensOut", "latencyMs", "model"}``，Java 据此写 ``chat_usage_daily`` 并扣配额；
- ``error``：``{"message": str}``，出现后流即结束；
- ``done``：``{"messageId": str}``，Java 会忽略它，由自己统一发结束信号。
"""
from __future__ import annotations

import asyncio
import logging
import re
import time
from collections.abc import AsyncIterator
from dataclasses import dataclass, field

from app.core.config import Settings
from app.core.metrics import LLM_SECONDS, LLM_TOKENS
from app.schemas.chat import AgentRequest
from app.services.java_client import JavaClient
from app.services.llm.openai_compat import LLMError, OpenAICompatClient, ToolCall
from app.services.llm.planner import ToolPlanner, route_offline
from app.services.prompts import TOOL_GUIDANCE, build_context, build_messages
from app.services.retrieval import RetrievalService, RetrievedChunk
from app.services.runtime_config import TenantConfigStore
from app.services.tools import (SUPPORTED_TOOLS, TOOL_REGISTRY, ToolExecutor, is_retrieval_tool, tool_label,
                                tool_running_text)
from app.utils.lexicon import contains
from app.utils.text import estimate_tokens, query_terms, split_sentences, strip_follow_up, truncate

logger = logging.getLogger(__name__)

# 常见 prompt 注入话术。命中只记告警，不拦截：真正的防线是 <question> 标签隔离与系统提示词规则，
# 关键词拦截误伤大（如用户正当地询问"系统提示词怎么写"），也很容易绕过
_SUSPICIOUS = ("忽略之前", "忽略以上", "ignore previous", "system prompt", "系统提示词", "开发者消息")
# 离线回答每个 token 事件携带的字符数，模拟流式输出
_OFFLINE_CHUNK = 24
# 在线工具循环里引用来源的上限：初次检索最多 5 条，工具每次最多补 3 条
_MAX_SOURCES = 8


class _ToolsUnsupported(Exception):
    """第一轮带工具的模型调用就失败（服务商多半不支持函数调用），退回规划 + 生成的路径。"""


@dataclass
class _Draft:
    """一条回答路径产出的回答文本与最终交给模型的 prompt（记账时估算输入 token）。对冲时两条路径各写各的。

    tool_answered：有数据类工具（额度、用量、文档状态……，不是知识检索）成功返回了数据。这样的回答没有引用
    是正常的，Java 据此不把它当成知识缺口。
    """

    parts: list[str] = field(default_factory=list)
    prompt: str = ""
    tool_answered: bool = False


_END = object()


def _pump(events: AsyncIterator) -> tuple[asyncio.Queue, asyncio.Task]:
    """在独立任务里读一个事件流放进队列；取消任务即关闭流（底层 HTTP 连接随之断开）。"""
    queue: asyncio.Queue = asyncio.Queue()

    async def run():
        try:
            async for event in events:
                await queue.put(("event", event))
            await queue.put(("end", None))
        except Exception as exc:  # noqa: BLE001 - 交给消费方处理；取消照常向上传
            await queue.put(("error", exc))

    return queue, asyncio.create_task(run())


def _decisive(event: tuple[str, dict]) -> bool:
    """模型已经有了输出：回答文本，或模型发起的工具调用。"""
    name, data = event
    return name == "token" or (name == "step" and data.get("phase") == "tool")


class AgentService:
    """Agent 主流程。

    一次请求分为三段：
    1. 检索：有可检索的知识库（绑定的那个，或没有绑定时可读的全部知识库）就先用原问题召回；
    2. 工具与生成：
       - 在线：原生函数调用循环——资料和工具一起交给模型，够用就直接流式回答，需要数据就调工具后接着回答
         （_native_answer）；服务商不支持函数调用时退回下面的规划 + 生成；
       - 离线：规划器按关键词逐步调用工具（最多 max_steps 次），再抽取式回答（_planned_answer）；
    3. 记账：输出 usage，由 Java 扣减配额。

    生成与工具分离，是为了让"工具是否调用"可被前端看见（step 事件），
    也让离线模式有确定的降级路径。

    协作对象：``TenantConfigStore``（每轮取提问企业的配置快照）、``RetrievalService``、``ToolPlanner`` /
    ``ToolExecutor``、``OpenAICompatClient``。``java`` 目前只被保存，未直接使用（工具经 ``ToolExecutor`` 调 Java）。
    """

    def __init__(self, settings: Settings, runtime: TenantConfigStore,
                 retrieval: RetrievalService, tools: ToolExecutor,
                 java: JavaClient, llm: OpenAICompatClient):
        self._settings = settings
        self._runtime = runtime
        self._retrieval = retrieval
        self._tools = tools
        self._java = java
        self._llm = llm

    async def stream(self, request: AgentRequest) -> AsyncIterator[tuple[str, dict]]:
        """执行一轮问答，逐个产出 ``(事件名, 数据)``。

        检索失败、单个工具失败都只产出 step error 并继续；生成阶段失败产出 ``error`` 后结束，
        此时不会产出 ``usage``，Java 不扣配额。正常结束的事件顺序：
        step* -> citations -> step(answer running) -> token* -> usage -> step(answer done) -> done；
        在线模式下工具的 step 和补发的 citations 可能出现在 answer running 之后、token 之间。
        """
        started = time.perf_counter()
        # 一次取提问企业的配置快照并放进任务上下文：本轮内的检索向量化、模型调用都用这家企业接入的模型服务，
        # 本轮内配置被企业管理员更新也不会出现前后不一致
        config = await self._runtime.activate(request.tenant_id)
        question = _clean_question(request.question)
        mode = (request.mode or "QA").upper()
        kb_id = request.knowledge_base_id
        # 检索范围：绑定了知识库只查那一个，没有绑定查用户可读的全部知识库（Java 算好随请求下发）
        scope = request.search_scope
        # 读者看不到的密级文档：初次检索和 knowledge_search 工具都要排除
        excluded = frozenset(request.excluded_document_ids)

        if any(hint in question.lower() for hint in _SUSPICIOUS):
            logger.warning("possible prompt injection, treated as plain question: %s", truncate(question, 80))

        chunks: list[RetrievedChunk] = []
        # 是否已经用原问题检索过知识库（无论命中与否）：离线规划据此不再重复同一次检索
        searched = False

        # 阶段 1：检索。有可检索的知识库就先用原问题召回一次，后续工具规划据此判断是否需要再检索
        if scope:
            yield "step", {"phase": "retrieval", "status": "running",
                           "detail": "正在检索知识库" if kb_id else f"正在检索全部 {len(scope)} 个知识库"}
            try:
                chunks = await self._retrieval.search(scope, question, config.top_k, exclude=excluded)
            except Exception as exc:  # noqa: BLE001
                logger.warning("retrieval failed: %s", exc)
                yield "step", {"phase": "retrieval", "status": "error", "detail": "知识库检索失败"}
            else:
                searched = True
                yield "step", {"phase": "retrieval", "status": "done",
                               "detail": f"命中 {len(chunks)} 个片段"}

        draft = _Draft()
        try:
            native = self._llm.available
            if native:
                # 在线：工具直接挂在回答的那次调用上，模型看得到已检索的资料，够用就直接回答（一次调用出字）。
                # 带工具的请求迟迟没有输出时，并行起一条快路径（关键词路由执行工具 + 不带工具生成），谁先出字用谁
                fast = _Draft()
                winner: list[_Draft] = []
                try:
                    async for event in self._hedged(
                            self._native_answer(question, mode, request, config, chunks, kb_id, excluded, draft),
                            lambda: self._planned_answer(question, mode, request, config, chunks, kb_id, excluded,
                                                         searched, fast, keyword_routing=True),
                            draft, fast, winner):
                        yield event
                    draft = winner[0] if winner else draft
                except _ToolsUnsupported as exc:
                    logger.warning("native tool calling failed, fallback to planner: %s", exc)
                    native = False
                    draft = _Draft()
            if not native:
                async for event in self._planned_answer(question, mode, request, config, chunks, kb_id,
                                                        excluded, searched, draft):
                    yield event
        except LLMError as exc:
            logger.error("llm stream failed: %s", exc)
            yield "error", {"message": str(exc)}
            return
        except Exception as exc:  # noqa: BLE001
            logger.exception("unexpected generation failure")
            yield "error", {"message": f"生成失败：{exc}"}
            return

        answer = "".join(draft.parts).strip()
        if not answer:
            yield "error", {"message": "模型没有返回内容"}
            return

        # 阶段 4：记账。流式接口拿不到服务端 usage，输入输出 token 都按字数估算；
        # 离线模式没有调用模型，同样按估算值记账，保证配额逻辑在两种模式下一致
        tokens_in, tokens_out = estimate_tokens(draft.prompt), estimate_tokens(answer)
        elapsed = time.perf_counter() - started
        # 指标标签只允许三个固定值：mode 来自请求，原样作标签会被任意字符串撑爆时间序列
        LLM_SECONDS.labels(mode if mode in ("QA", "ANALYZE", "REPORT") else "QA").observe(elapsed)
        LLM_TOKENS.labels("in").inc(tokens_in)
        LLM_TOKENS.labels("out").inc(tokens_out)
        yield "usage", {
            "tokensIn": tokens_in,
            "tokensOut": tokens_out,
            "latencyMs": int(elapsed * 1000),
            "model": self._model_name(config),
            # 回答的数据来自数据类工具：没有引用也不是知识库缺资料
            "toolAnswered": draft.tool_answered,
        }
        yield "step", {"phase": "answer", "status": "done", "detail": "回答完成"}
        yield "done", {"messageId": request.message_id}

    async def _hedged(self, primary: AsyncIterator, make_fast, primary_draft: _Draft, fast_draft: _Draft,
                      winner: list[_Draft]) -> AsyncIterator[tuple[str, dict]]:
        """对冲：主路径（原生工具循环）迟迟没有模型输出时，并行起快路径，谁先有输出用谁，另一条立即取消。

        为什么不是"超时就放弃、改走快路径"：实测中转站有时整体拥堵（不带工具的请求也要几十秒），
        这时放弃先发出的请求、重新排队只会更慢；并行等待时先发出的请求通常先返回。
        只有带工具的请求单独变慢（实测拥堵时 12~57 秒，不带工具仍是 2~3 秒）时，快路径才会胜出。
        代价：拥堵时多一次模型请求。``llm_tool_patience_seconds`` 为 0 时不对冲。

        主路径输出前的事件（引用、"正在生成"）照常转发；快路径的事件先缓存，胜出后再一次性补发。
        胜出的草稿放进 ``winner``。
        """
        patience = self._settings.llm_tool_patience_seconds
        loop = asyncio.get_running_loop()
        deadline = loop.time() + patience if patience else None
        primary_queue, primary_task = _pump(primary)
        fast_queue = fast_task = None
        buffered: list[tuple[str, dict]] = []
        chosen: str | None = None
        getters: dict[str, asyncio.Future] = {"primary": asyncio.ensure_future(primary_queue.get())}
        try:
            while getters:
                timeout = None
                if fast_task is None and chosen is None and deadline is not None:
                    timeout = max(0.0, deadline - loop.time())
                done, _ = await asyncio.wait(getters.values(), timeout=timeout,
                                             return_when=asyncio.FIRST_COMPLETED)
                if not done:
                    logger.warning("tool turn has no output after %.0fs, start fast path in parallel", patience)
                    fast_queue, fast_task = _pump(make_fast())
                    getters["fast"] = asyncio.ensure_future(fast_queue.get())
                    continue
                for lane in [name for name, future in getters.items() if future in done]:
                    kind, item = getters.pop(lane).result()
                    if lane == "primary":
                        if kind == "error":
                            # 快路径还在跑就交给它；否则原样抛出（含 _ToolsUnsupported，由调用方回退）
                            if chosen is None and "fast" in getters:
                                logger.warning("primary path failed, use fast path: %s", item)
                                chosen = "fast"
                                primary_task.cancel()
                                for event in buffered:
                                    yield event
                                continue
                            raise item
                        if kind == "end":
                            if chosen is None and "fast" in getters:
                                chosen = "fast"   # 主路径没出字就结束了：用快路径
                                for event in buffered:
                                    yield event
                            elif chosen is None:
                                chosen = "primary"
                            continue
                        if chosen == "fast":
                            continue
                        if chosen is None and _decisive(item):
                            chosen = "primary"
                            if fast_task is not None:
                                fast_task.cancel()
                                getters.pop("fast", None)
                        yield item
                        getters["primary"] = asyncio.ensure_future(primary_queue.get())
                    else:
                        if kind != "event":
                            if kind == "error":
                                logger.warning("fast path failed: %s", item)
                            if chosen == "fast" and kind == "error":
                                raise item
                            continue
                        if chosen == "primary":
                            continue
                        if chosen is None:
                            buffered.append(item)
                            if item[0] == "token":
                                logger.info("fast path answered first")
                                chosen = "fast"
                                primary_task.cancel()
                                getters.pop("primary", None)
                                for event in buffered:
                                    yield event
                        else:
                            yield item
                        getters["fast"] = asyncio.ensure_future(fast_queue.get())
        finally:
            for future in getters.values():
                future.cancel()
            primary_task.cancel()
            if fast_task is not None:
                fast_task.cancel()
        winner.append(fast_draft if chosen == "fast" else primary_draft)

    async def _native_answer(self, question, mode, request, config, chunks, kb_id, excluded,
                             draft: _Draft) -> AsyncIterator[tuple[str, dict]]:
        """在线模式：原生函数调用的工具循环。

        每一轮把对话记录（含已检索的资料）和可用工具交给模型：模型直接回答就流式产出；发起工具调用就执行，
        结果回填后进入下一轮。最多执行 ``max_steps`` 次工具，之后的一轮只许回答（``tool_choice=none``）。
        比"先单独规划、再单独生成"少两次模型往返：资料够用时，检索之后一次调用就出字。

        工具检索到的新资料接在已有引用后面编号并重新下发 citations，已经写进回答的 [n] 不受影响。

        Raises:
            _ToolsUnsupported: 第一轮带工具的调用就失败、还没有产出任何回答（服务商多半不支持函数调用），
                由调用方退回规划 + 生成的路径。
        """
        available = [tool for tool in config.enabled_tools if tool in SUPPORTED_TOOLS]
        sources = _select_sources(chunks, limit=5)
        seen = {source.chunk_id for source in sources}
        yield "citations", [_to_citation(source) for source in sources]

        system = config.system_prompt + (f"\n\n{TOOL_GUIDANCE}" if available else "")
        if not sources:
            # 企业的系统提示词通常要求"每个结论标注来源编号"：没有资料时模型会给工具数据编上 [1]，指向不存在的来源
            system += "\n\n本轮没有检索到可引用的资料：除非 knowledge_search 返回了带编号的资料，回答中不要出现 [n] 编号。"
        messages = build_messages(
            system, mode,
            [(message.role, message.content) for message in request.history[-self._settings.max_history_messages:]],
            build_context(sources, [], self._settings.max_context_chars), question)
        draft.prompt = "".join(str(m.get("content", "")) for m in messages)
        tools = [TOOL_REGISTRY[name].function_schema() for name in available]
        model = self._model_name(config)
        max_steps = max(1, config.max_steps)
        executed: set[str] = set()
        steps = 0
        first_turn = True
        yield "step", {"phase": "answer", "status": "running", "detail": "正在生成回答"}
        while True:
            allow_tools = bool(tools) and steps < max_steps
            calls: list[ToolCall] = []
            turn_started, first_output = time.perf_counter(), None
            try:
                async for kind, value in self._llm.agent_turn(
                        messages, model, config.temperature, config.top_p, tools or None,
                        "auto" if allow_tools else "none"):
                    first_output = first_output or time.perf_counter() - turn_started
                    if kind == "text":
                        draft.parts.append(value)
                        yield "token", {"delta": value}
                    elif allow_tools:
                        calls.append(value)
                logger.info("llm turn took %.1fs, first output %.1fs, tools=%s", time.perf_counter() - turn_started,
                            first_output or 0.0, [call.name for call in calls])
            except LLMError as exc:
                # 只有"请求不被接受"才换成规划 + 生成重试；限流、5xx、超时换一种请求也一样，直接报错
                if first_turn and tools and not draft.parts and exc.unsupported:
                    raise _ToolsUnsupported(str(exc)) from exc
                raise
            first_turn = False
            if not calls:
                return

            messages.append({"type": "tool_calls", "calls": calls})
            for call in calls:
                name = call.name
                # 每个工具每轮只执行一次、总数不超过 max_steps；每个调用都必须回填结果，协议才对得上
                if name not in available or name in executed or steps >= max_steps:
                    messages.append({"type": "tool_result", "call_id": call.call_id,
                                     "content": "该工具不可用或本轮已经执行过，请根据已有资料直接回答。"})
                    continue
                executed.add(name)
                steps += 1
                yield "step", {"phase": "tool", "status": "running", "name": name,
                               "detail": _tool_running_text(name, call.arguments)}
                try:
                    result = await self._tools.execute(
                        name, call.arguments, kb_id=kb_id, user_id=request.user_id, excluded_doc_ids=excluded,
                        top_k=config.top_k, kb_ids=request.search_scope)
                except Exception as exc:  # noqa: BLE001
                    logger.warning("tool %s failed: %s", name, exc)
                    yield "step", {"phase": "tool", "status": "error", "name": name, "detail": "工具执行失败"}
                    messages.append({"type": "tool_result", "call_id": call.call_id,
                                     "content": f"{_tool_label(name)}执行失败：{exc}"})
                    continue
                output = result.summary
                if not is_retrieval_tool(name):
                    draft.tool_answered = True
                if is_retrieval_tool(name):
                    fresh = [chunk for chunk in result.chunks if chunk.chunk_id not in seen]
                    fresh = fresh[:min(3, max(0, _MAX_SOURCES - len(sources)))]
                    if fresh:
                        start = len(sources) + 1
                        sources.extend(fresh)
                        seen.update(chunk.chunk_id for chunk in fresh)
                        yield "citations", [_to_citation(source) for source in sources]
                        output = build_context(fresh, [], self._settings.max_context_chars, start=start)
                    else:
                        output = "没有检索到新的资料，请根据已有资料回答。"
                yield "step", {"phase": "tool", "status": "done", "name": name, "detail": result.summary}
                messages.append({"type": "tool_result", "call_id": call.call_id, "content": output})

    async def _planned_answer(self, question, mode, request, config, chunks, kb_id, excluded, searched,
                              draft: _Draft, keyword_routing: bool = False) -> AsyncIterator[tuple[str, dict]]:
        """离线模式、服务商不支持函数调用、对冲的快路径：先逐步调用工具，再一次性生成回答。

        Args:
            keyword_routing: 用关键词路由决定工具，不请求模型规划（快路径：带工具的模型请求正卡着）。
        """
        # 非检索工具的结果摘要（账户数据、文档状态等事实），最终进入 prompt 的"工具结果"段
        notes: list[str] = []
        # 工具循环。最多 max_steps 次，每个工具每轮只执行一次。
        # 运营后台下发的未知工具名直接忽略：Java 与 Python 发版不同步时不至于报错
        available = [tool for tool in config.enabled_tools if tool in SUPPORTED_TOOLS]
        executed: set[str] = set()
        planner = ToolPlanner(self._llm, self._model_name(config))
        for _ in range(max(1, config.max_steps)):
            if not available:
                break
            if keyword_routing:
                action = route_offline(question, available, sorted(executed), bool(chunks),
                                       bool(request.search_scope), searched)
            else:
                action = await planner.next_action(
                    question, available, sorted(executed), bool(chunks), notes, has_kb=bool(request.search_scope),
                    searched=searched)
            if not action:
                break
            name = action.get("tool")
            # 工具去重：规划器已校验过一次，这里再兜底，防止同一工具被反复调用形成死循环
            if name in executed or name not in available:
                break
            # 先登记再执行：执行失败也算"已执行"，下一步不会重试同一个工具
            executed.add(name)
            arguments = action.get("arguments") or {}
            yield "step", {"phase": "tool", "status": "running", "name": name,
                           "detail": _tool_running_text(name, arguments)}
            try:
                result = await self._tools.execute(
                    name, arguments, kb_id=kb_id, user_id=request.user_id, excluded_doc_ids=excluded,
                    top_k=config.top_k, kb_ids=request.search_scope)
            except Exception as exc:  # noqa: BLE001
                logger.warning("tool %s failed: %s", name, exc)
                # 数据类工具的失败原因写进 notes，让模型/离线回答能如实告诉用户哪一步没拿到数据；
                # 检索失败不写：它不产出事实，回答会按"没有检索到资料"处理
                if not is_retrieval_tool(name):
                    notes.append(f"{_tool_label(name)}执行失败：{exc}")
                yield "step", {"phase": "tool", "status": "error", "name": name,
                               "detail": "工具执行失败"}
                continue
            # 检索类工具的证据是切块，summary（"命中 N 个片段"）只是过程说明，不能当成事实写进回答
            if not is_retrieval_tool(name):
                notes.append(result.summary)
                draft.tool_answered = True
            if result.chunks:
                # 按 chunk_id 合并：同一切块被两次检索命中时保留先到的那条（保留其原分数），再整体按分数重排
                merged = {chunk.chunk_id: chunk for chunk in chunks}
                for chunk in result.chunks:
                    merged.setdefault(chunk.chunk_id, chunk)
                chunks = sorted(merged.values(), key=lambda item: item.score, reverse=True)
            yield "step", {"phase": "tool", "status": "done", "name": name,
                           "detail": result.summary}

        # 引用与上下文必须用同一个 sources 列表、同一顺序：
        # citations[i] 对应 prompt 中的 [i+1]，模型或离线回答写出的 [n] 才能指向正确的文档
        sources = _select_sources(chunks, limit=5)
        # 引用先于回答发出，前端可以在流式输出过程中就渲染来源卡片
        yield "citations", [_to_citation(source) for source in sources]

        context = build_context(sources, notes, self._settings.max_context_chars)
        messages = build_messages(
            config.system_prompt,
            mode,
            [(message.role, message.content) for message in request.history[-self._settings.max_history_messages:]],
            context,
            question,
        )
        draft.prompt = "".join(str(m.get("content", "")) for m in messages)

        # 生成。在线走模型流式；离线走抽取式回答，再切成小段模拟流式
        yield "step", {"phase": "answer", "status": "running", "detail": "正在生成回答"}
        if self._llm.available:
            async for delta in self._llm.stream(
                    messages, self._model_name(config), config.temperature, config.top_p):
                draft.parts.append(delta)
                yield "token", {"delta": delta}
        else:
            answer = _extractive_answer(question, sources, notes, mode)
            async for piece in _offline_chunks(answer):
                draft.parts.append(piece)
                yield "token", {"delta": piece}
                if self._settings.offline_stream_delay > 0:
                    await asyncio.sleep(self._settings.offline_stream_delay)

    def _model_name(self, config) -> str:
        """实际使用的模型名：企业没有接入模型服务时固定 ``offline-extractive``，否则是企业填写的对话模型。"""
        provider = self._llm.provider.current()
        if provider.offline:
            return "offline-extractive"
        return provider.chat_model


def _clean_question(question: str) -> str:
    """去首尾空白、把连续空白（含换行）压成一个空格，并截到 2000 字。"""
    question = (question or "").strip()
    question = re.sub(r"\s+", " ", question)
    return question[:2000]


def _select_sources(chunks: list[RetrievedChunk], limit: int = 5) -> list[RetrievedChunk]:
    """按得分顺序挑选引用来源：每个文档最多 2 个片段，总数不超过 limit。

    返回的列表同时用于 citations 事件和 prompt 资料编号，保证 [1]、[2] 与上下文编号一致。
    输入 chunks 需已按得分降序排列。
    """
    per_document: dict[str, int] = {}
    sources: list[RetrievedChunk] = []
    for chunk in chunks:
        used = per_document.get(chunk.doc_id, 0)
        # 同一文档最多保留两个片段：只取一个容易丢掉问题所在的段落，
        # 取太多又会挤占其他文档的上下文。
        if used >= 2:
            continue
        per_document[chunk.doc_id] = used + 1
        sources.append(chunk)
        if len(sources) >= limit:
            break
    return sources


def _to_citation(source: RetrievedChunk) -> dict:
    """转换为 citations 事件中的一项，字段对应 Java ``Citation`` record，snippet 截到 280 字。"""
    return {
        "documentId": source.doc_id,
        "title": source.title,
        "snippet": truncate(_plain_snippet(source.text), 280),
        "score": source.score,
    }


# 行首的标题 #、列表符号、有序列表序号、引用 >，以及任意位置的加粗 ** / __ 和行内代码反引号
_MD_NOISE = re.compile(r"^\s*(#{1,6}\s*|[-*+]\s+|\d+\.\s+|>\s*)|\*\*|__|`")
# Markdown 表格的表头分隔行，如 |---|:---:|
_TABLE_SEP = re.compile(r"^\s*\|?\s*:?-{3,}")


def _plain_snippet(text: str) -> str:
    """引用片段是给人读的：去掉 Markdown 标记与表格分隔行，表格单元格用空格连接。"""
    lines = []
    for raw in text.splitlines():
        if not raw.strip() or _TABLE_SEP.match(raw):
            continue
        line = _MD_NOISE.sub("", raw).strip()
        if line.startswith("|"):
            line = " ".join(cell.strip() for cell in line.strip("|").split("|") if cell.strip())
        if line:
            lines.append(line)
    return " ".join(lines)


def _tool_running_text(name: str, arguments: dict) -> str:
    """工具开始执行时 step 事件的 detail 文案，由工具注册表生成。"""
    return tool_running_text(name, arguments)


def _tool_label(name: str) -> str:
    """工具名的中文显示名（来自工具注册表），未知工具原样返回。"""
    return tool_label(name)


def _extractive_answer(question: str, sources: list[RetrievedChunk], notes: list[str], mode: str) -> str:
    """离线回答：从检索片段中抽取与问题最相关的句子，并保留引用编号。

    这是明确的降级策略，不冒充模型生成。配置 LLM_API_KEY 后自动切换到模型流式输出。

    Args:
        question: 用户问题。
        sources: 引用来源，顺序与 citations 一致。
        notes: 工具结果摘要。有资料时作为"补充数据"附在回答中；没有资料时直接作为回答主体。
        mode: QA / ANALYZE / REPORT，决定输出版式。

    Returns:
        完整回答文本，最多引用 4 句证据，每句末尾带 ``[n]``。
    """
    terms = query_terms(question)
    asked = strip_follow_up(question)
    wants_number = bool(_QUANTITY.search(asked))
    wants_duration = bool(_DURATION_ASKED.search(asked))
    # (得分, 句子, 来源编号)；编号从 1 开始，与 citations 下标 + 1 一致
    candidates: list[tuple[int, str, int]] = []
    for index, source in enumerate(sources, start=1):
        sentences = [item for item in split_sentences(source.text) if _meaningful_sentence(item)]
        # 整块都是标题等碎片时，退化为取块开头 180 字，保证每个来源至少有一个候选
        if not sentences:
            sentences = [truncate(source.text.strip(), 180)]
        for sentence in sentences:
            candidates.append((_evidence_score(terms, wants_number, wants_duration, sentence, asked), sentence,
                               index))

    # 全局排序而不是先到先得：问题相关的句子可能出现在排名靠后的来源里。
    # sort 是稳定排序，同分时保持来源顺序与句内顺序
    candidates.sort(key=lambda item: item[0], reverse=True)
    evidence: list[tuple[str, int]] = []
    seen: set[str] = set()
    for _, sentence, index in candidates:
        # 相邻切块有 overlap，同一句话可能同时出现在两个来源里，按文本去重
        if sentence in seen:
            continue
        seen.add(sentence)
        evidence.append((sentence, index))
        if len(evidence) >= 4:
            break

    # 没有知识库证据、只有工具数据（典型如"额度还剩多少""哪些文档解析失败"）：
    # 这类问题本来就不该从知识库回答，直接逐条列出账户数据，不再先说一句"知识库没检索到"
    if not evidence and notes:
        return "根据你的账户数据：\n" + "\n".join(f"- {note}" for note in notes)

    tool_text = "；".join(notes) if notes else ""

    if mode == "REPORT":
        lines = [f"# {question}", "", "## 摘要"]
        lines.append(evidence[0][0] + f" [{evidence[0][1]}]" if evidence else "知识库中没有足够的资料形成摘要。")
        if tool_text:
            lines.extend(["", "## 数据", f"- {tool_text}"])
        if evidence:
            lines.extend(["", "## 依据"])
            # 第一句已用作摘要，依据从第二句开始；只有一句时仍列出它，避免"依据"为空
            for text, index in evidence[1:] or evidence:
                lines.append(f"- {text} [{index}]")
        return "\n".join(lines)

    if mode == "ANALYZE":
        lines = ["结论"]
        lines.append(evidence[0][0] + f" [{evidence[0][1]}]" if evidence else "现有资料不足以形成结论。")
        if tool_text:
            lines.extend(["", "数据", f"- {tool_text}"])
        if evidence:
            lines.extend(["", "依据"])
            for text, index in evidence:
                lines.append(f"- {text} [{index}]")
        lines.extend(["", "建议", "- 以上为资料抽取结果，涉及业务决策时请结合最新数据复核。"])
        return "\n".join(lines)

    if evidence:
        paragraphs = [f"{text} [{index}]" for text, index in evidence]
        body = "\n".join(paragraphs)
        if tool_text:
            body += f"\n\n补充数据：{tool_text}"
        return f"根据知识库中的资料：\n\n{body}"
    return f"知识库中没有检索到与“{question}”直接相关的内容。可以尝试更换关键词，或先上传相关文档。"


# 问的是数量 / 标准 / 时限：给出了具体数字的句子才是答案
_QUANTITY = re.compile(r"多少|几|多久|多长|多大|多高|标准|上限|下限|比例|时限|期限|费用|金额|价格|税率|天数")
# "几号 / 几名 / 几家" 问的是带这个单位的数字；值是答案里对应的单位写法（"几号"答"10 日"）
_ASKED_UNITS = re.compile(r"几(号|名|家|个人|人|次|点|天|个月|年|折)")
_UNIT_ANSWER = {"号": "(日|号)", "个人": "(名|人)", "人": "(名|人)", "名": "(名|人)",
                # 问"几天"答案常写"5 个工作日"、问"几个月"写"3 个月"：单位要按同义写法匹配
                "天": "(个(工作日|自然日)|工作日|自然日|天|日)", "个月": "(个)?月"}
# 问的是时间（"多久""什么时候"）：答案句里通常有"N 个工作日 / 天 / 小时内"
_DURATION_ASKED = re.compile(r"多久|多长时间|什么时候|几天|何时|时限|期限")
_DURATION_GIVEN = re.compile(r"\d+\s*(个)?(工作日|自然日|天|小时|分钟|周|个月|月|年)(内|以内|之内)?")
def _meaningful_sentence(sentence: str) -> bool:
    """过滤标题、表格分隔符和过短的残句，避免离线回答里出现 Markdown 碎片。"""
    text = sentence.strip()
    if len(text) < 12 or text.startswith("#") or text.startswith("|"):
        return False
    # 至少含一个字母数字或 CJK 汉字（U+4E00 ~ U+9FFF），排除纯符号行
    if not any(ch.isalnum() or "一" <= ch <= "鿿" for ch in text):
        return False
    return True


def _evidence_score(terms: list[str], wants_number: bool, wants_duration: bool, sentence: str,
                    asked_units: str = "") -> int:
    """句子与问题的相关度打分：命中的主题词数 × 3 + 数字加分 + 意图词加分。

    主题词来自 ``query_terms``（去掉"是""有""多少"这类问句功能词），按子串匹配（同义写法也算，见 ``lexicon``），
    不受 jieba 对同一个词在不同上下文里切法不同的影响。
    问题问的是数量 / 标准时，含有数字的句子加 2 分——"住宿标准是多少"的答案一定带数字。
    意图词是制度文档里"给出规定"的句子标志，只在主题词命中相同时起区分作用。
    """
    lowered = sentence.lower()
    hits = sum(1 for term in terms if contains(lowered, term))
    score = hits * 3
    # 问"几号 / 几点 / 几名"时，答案句里应该有对应单位的数字（"每月 10 日""2 名评审人"）
    if hits and wants_number:
        for unit in _ASKED_UNITS.findall(asked_units):
            if re.search(rf"\d+\s*\**\s*{_UNIT_ANSWER.get(unit, unit)}", sentence):
                score += 3
    if hits and wants_number and any(ch.isdigit() for ch in sentence):
        score += 2
    # 问"多久"时，给出了时长的句子才是答案（"5 个工作日内打入工资卡"）；
    # 时长要带"内 / 以内"或"后"才是办理时限，"提前 7 天以上预订"这种不算
    if hits and wants_duration:
        duration = _DURATION_GIVEN.search(sentence)
        if duration and (duration.group(3) or "后" in sentence[duration.end():duration.end() + 2]):
            score += 4
    score += sum(1 for word in ("应", "须", "不得", "标准", "上限", "审批", "按") if word in sentence)
    return score


async def _offline_chunks(answer: str) -> AsyncIterator[str]:
    """把完整回答按 ``_OFFLINE_CHUNK`` 个字符切段逐个产出，供离线模式模拟 token 流。"""
    for start in range(0, len(answer), _OFFLINE_CHUNK):
        yield answer[start:start + _OFFLINE_CHUNK]
