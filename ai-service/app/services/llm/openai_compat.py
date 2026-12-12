"""OpenAI 兼容的对话客户端，支持两种接口协议。

链路位置：``ToolPlanner`` 用 ``chat`` 做工具规划（可带 function calling 的 ``tools``）；``AgentService`` 用 ``stream`` 生成最终回答。
离线模式（未配置模型地址或密钥）下 ``available`` 为 False，两个调用方都会走各自的降级路径。

**两种协议**（企业在 Agent 配置里选，``ProviderConfig.wire_api``）：

- ``chat``：``/chat/completions``，几乎所有服务商和中转站都支持；
- ``responses``：``/responses``，OpenAI 的新接口，Codex 用的就是它。很多中转站的 Codex 通道只有这条路径快——
  实测同一个中转站、同一个模型，Chat Completions 首字 3~31 秒，Responses 首字约 2 秒。

Responses 请求按 Codex 的形态组织，否则会落到中转站的慢通道（实测）：
始终流式（非流式请求会被慢速处理）；系统提示词作为 ``system`` 消息放进 ``input``，不用 ``instructions`` 字段
（中转站要用它自己的 Codex 指令，带了自定义 instructions 首字 49 秒）；函数声明带 ``strict: false``
（不带时 15~30 秒，带了约 2 秒）；``store: false`` 不在服务端保存对话。
"""
from __future__ import annotations

import json
import logging
from dataclasses import dataclass, field
from typing import AsyncIterator

import httpx

from app.core.config import Settings
from app.services.http_pool import HttpPool
from app.services.provider import WIRE_RESPONSES, ProviderConfig, ProviderResolver

logger = logging.getLogger(__name__)


class LLMError(RuntimeError):
    """模型服务调用失败：网络错误、非 2xx 响应或响应结构不符合预期。

    Attributes:
        status: 服务端返回的 HTTP 状态码；网络错误、超时、响应格式异常时为 None。
    """

    def __init__(self, message: str, status: int | None = None):
        super().__init__(message)
        self.status = status

    @property
    def unsupported(self) -> bool:
        """请求本身不被接受（400 / 404 / 422）：多半是服务商不支持函数调用或某个参数，换一种请求可能成功。
        限流（429）、5xx、超时不算——换一种请求还是同样的结果，只会白白多发请求。"""
        return self.status in (400, 404, 422)


@dataclass
class ToolCall:
    """模型返回的一次函数调用。

    Attributes:
        name: 函数（工具）名。
        arguments: 解析后的参数对象；模型给出的 JSON 非法或不是对象时为空字典，交给工具做必填校验。
        call_id: 服务端给这次调用的编号；回填工具结果时要带上，协议靠它把结果和调用对应起来。
    """

    name: str
    arguments: dict = field(default_factory=dict)
    call_id: str = ""


@dataclass
class ChatResult:
    """非流式对话的结果。

    Attributes:
        content: 模型回复正文；服务端返回 null 时为空串。
        prompt_tokens: 服务端统计的输入 token 数，未返回 usage 时为 0。
        completion_tokens: 服务端统计的输出 token 数，未返回 usage 时为 0。
        model: 服务端实际使用的模型名，缺失时为请求时传入的模型名。
        tool_calls: 模型选择调用的函数，按返回顺序；未传 tools 或模型不支持时为空列表。
    """

    content: str
    prompt_tokens: int = 0
    completion_tokens: int = 0
    model: str = ""
    tool_calls: list[ToolCall] = field(default_factory=list)


class OpenAICompatClient:
    """OpenAI 兼容的对话客户端：一次性对话（工具规划）与流式对话（回答），按企业选择的协议发请求。

    没有引入 openai SDK：两种协议只用到很小的一部分，httpx 足够，也更容易看清协议细节。
    连接复用（``HttpPool``）：中转站多在境外，每次新建连接都要多付一次约 0.5 秒的 TLS 握手。

    接口地址、密钥、协议每次调用前从 ``ProviderResolver`` 现取当前企业的配置：企业改了配置立即生效。
    """

    def __init__(self, settings: Settings, provider: ProviderResolver | None = None):
        self._settings = settings
        self._provider = provider or ProviderResolver(settings)
        self._pool = HttpPool(settings.llm_timeout_seconds)
        # 拒绝 temperature / top_p 的 (地址, 模型)：OpenAI 的推理模型不接受采样参数，遇到一次就记住，之后不再发
        self._no_sampling: set[tuple[str, str]] = set()

    @property
    def provider(self) -> ProviderResolver:
        return self._provider

    @property
    def available(self) -> bool:
        """当前企业是否接入了模型服务（非离线模式）。"""
        return not self._provider.current().offline

    async def aclose(self) -> None:
        await self._pool.aclose()

    async def chat(self, messages: list[dict], model: str, temperature: float,
                   top_p: float, max_tokens: int = 512, tools: list[dict] | None = None,
                   provider: ProviderConfig | None = None, timeout: float | None = None,
                   wire_api: str | None = None) -> ChatResult:
        """一次性对话。

        Args:
            tools: OpenAI Chat Completions 格式的工具声明；传入时由模型自行决定是否调用。
                为 None 或空列表时不发送工具字段，兼容不支持函数调用的服务商。
            provider: 指定模型服务（连通性测试用页面上未保存的值），默认当前企业的。
            timeout: 本次请求的超时（秒），默认 ``llm_timeout_seconds``。
            wire_api: 覆盖协议（连通性测试两种都测），默认用 ``provider`` 的。

        Raises:
            LLMError: 调用失败或响应结构异常。
        """
        provider = provider or self._provider.current()
        if (wire_api or provider.wire_api) == WIRE_RESPONSES:
            return await self._responses_chat(messages, model, temperature, top_p, tools, provider, timeout)
        payload = {
            "model": model,
            "messages": messages,
            "max_tokens": max_tokens,
            "stream": False,
            **self._sampling(provider, model, temperature, top_p),
        }
        if tools:
            payload["tools"] = tools
            payload["tool_choice"] = "auto"
        response = await self._post(provider, "/chat/completions", payload, timeout)
        try:
            data = response.json()
            choices = data.get("choices") or []
            message = choices[0]["message"] if choices else {}
            content = message.get("content", "")
            usage = data.get("usage") or {}
            return ChatResult(
                content=content or "",
                prompt_tokens=int(usage.get("prompt_tokens", 0)),
                completion_tokens=int(usage.get("completion_tokens", 0)),
                model=data.get("model", model),
                tool_calls=_parse_tool_calls(message.get("tool_calls")),
            )
        except (KeyError, ValueError, TypeError) as exc:
            raise LLMError(f"模型响应格式异常: {exc}") from exc

    async def stream(self, messages: list[dict], model: str, temperature: float,
                     top_p: float) -> AsyncIterator[str]:
        """流式对话，逐段产出增量文本。

        Raises:
            LLMError: 网络错误或非 2xx 响应。已经产出的部分不会回滚。
        """
        provider = self._provider.current()
        if provider.wire_api == WIRE_RESPONSES:
            async for event in self._responses_events(
                    provider, _responses_payload(messages, model, None,
                                                 self._sampling(provider, model, temperature, top_p))):
                if event.get("type") == "response.output_text.delta" and event.get("delta"):
                    yield event["delta"]
            return
        payload = {"model": model, "messages": messages, "stream": True,
                   **self._sampling(provider, model, temperature, top_p)}
        async for chunk in self._sse(provider, "/chat/completions", payload):
            # 部分服务商会在末尾发一个 choices 为空、只带 usage 的 chunk
            choices = chunk.get("choices") or []
            if not choices:
                continue
            # 首个 chunk 的 delta 通常只有 role，没有 content
            text = (choices[0].get("delta") or {}).get("content")
            if text:
                yield text

    async def agent_turn(self, messages: list[dict], model: str, temperature: float, top_p: float,
                         tools: list[dict] | None, tool_choice: str = "auto") -> AsyncIterator[tuple[str, object]]:
        """Agent 的一轮模型调用（流式）：边产出回答文本，边收集模型发起的工具调用。

        Args:
            messages: 与协议无关的对话记录。除普通的 ``{"role", "content"}`` 消息外，还可以有
                ``{"type": "tool_calls", "calls": [ToolCall]}``（模型上一轮发起的调用）和
                ``{"type": "tool_result", "call_id", "content"}``（工具结果），这里按协议转换。
            tools: Chat Completions 格式的工具声明；为空时不发工具。
            tool_choice: ``auto`` 由模型决定，``none`` 只许回答。

        Yields:
            ``("text", 增量文本)``，以及流结束时的 ``("tool_call", ToolCall)``。

        Raises:
            LLMError: 调用失败。
        """
        async for kind, value in self._turn_events(messages, model, temperature, top_p, tools, tool_choice):
            if kind != "progress":
                yield kind, value

    async def _turn_events(self, messages, model, temperature, top_p, tools, tool_choice):
        """``agent_turn`` 的原始事件：``text`` / ``tool_call``，以及函数调用正在生成时的 ``progress``。"""
        provider = self._provider.current()
        sampling = self._sampling(provider, model, temperature, top_p)
        if provider.wire_api == WIRE_RESPONSES:
            payload = _responses_payload(messages, model, tools, sampling)
            if tools:
                payload["tool_choice"] = tool_choice
            async for event in self._responses_events(provider, payload):
                kind = event.get("type")
                if kind == "response.output_text.delta" and event.get("delta"):
                    yield "text", event["delta"]
                elif kind == "response.function_call_arguments.delta":
                    yield "progress", None
                elif kind == "response.output_item.done":
                    item = event.get("item") or {}
                    if item.get("type") == "function_call" and item.get("name"):
                        yield "tool_call", ToolCall(str(item["name"]), _parse_arguments(item.get("arguments")),
                                                    str(item.get("call_id") or item.get("id") or ""))
            return

        payload = {"model": model, "messages": _chat_messages(messages), "stream": True, **sampling}
        if tools:
            payload["tools"] = tools
            payload["tool_choice"] = tool_choice
        # 流式的函数调用是分片到达的：按 index 拼接 id、函数名和参数字符串，流结束后再产出
        pending: dict[int, dict] = {}
        async for chunk in self._sse(provider, "/chat/completions", payload):
            choices = chunk.get("choices") or []
            if not choices:
                continue
            delta = choices[0].get("delta") or {}
            if delta.get("content"):
                yield "text", delta["content"]
            for part in delta.get("tool_calls") or []:
                slot = pending.setdefault(int(part.get("index") or 0), {"id": "", "name": "", "arguments": ""})
                slot["id"] = part.get("id") or slot["id"]
                function = part.get("function") or {}
                slot["name"] += function.get("name") or ""
                slot["arguments"] += function.get("arguments") or ""
                yield "progress", None
        for index in sorted(pending):
            slot = pending[index]
            if slot["name"]:
                yield "tool_call", ToolCall(slot["name"], _parse_arguments(slot["arguments"]),
                                            slot["id"] or f"call_{index}")

    # ------------------------------------------------------------------ Responses 协议

    async def _responses_chat(self, messages, model, temperature, top_p, tools, provider, timeout) -> ChatResult:
        """Responses 协议的一次性对话：按流式请求，把文本增量和函数调用收齐。"""
        payload = _responses_payload(messages, model, tools, self._sampling(provider, model, temperature, top_p))
        text: list[str] = []
        calls: list[ToolCall] = []
        usage: dict = {}
        served_model = model
        async for event in self._responses_events(provider, payload, timeout):
            kind = event.get("type")
            if kind == "response.output_text.delta":
                text.append(event.get("delta") or "")
            elif kind == "response.output_item.done":
                item = event.get("item") or {}
                if item.get("type") == "function_call" and item.get("name"):
                    calls.append(ToolCall(str(item["name"]), _parse_arguments(item.get("arguments"))))
            elif kind == "response.completed":
                response = event.get("response") or {}
                usage = response.get("usage") or {}
                served_model = response.get("model") or model
        return ChatResult(content="".join(text), prompt_tokens=int(usage.get("input_tokens", 0)),
                          completion_tokens=int(usage.get("output_tokens", 0)), model=served_model,
                          tool_calls=calls)

    async def _responses_events(self, provider: ProviderConfig, payload: dict,
                                timeout: float | None = None) -> AsyncIterator[dict]:
        """``/responses`` 的事件流。``response.failed`` / ``error`` 事件转成 LLMError。"""
        async for event in self._sse(provider, "/responses", payload, timeout):
            kind = event.get("type")
            if kind in ("response.failed", "error"):
                error = (event.get("response") or {}).get("error") or event.get("error") or event
                message = error.get("message") if isinstance(error, dict) else str(error)
                raise LLMError(f"模型服务返回错误: {message}")
            yield event
            if kind in ("response.completed", "response.incomplete"):
                return

    # ------------------------------------------------------------------ 传输

    def _sampling(self, provider: ProviderConfig, model: str, temperature: float, top_p: float) -> dict:
        """采样参数；这个 (地址, 模型) 拒绝过采样参数时不发。"""
        if (provider.base_url, model) in self._no_sampling:
            return {}
        return {"temperature": temperature, "top_p": top_p}

    def _remember_no_sampling(self, provider: ProviderConfig, payload: dict, response: httpx.Response) -> bool:
        """400 且说的是采样参数不支持：记住并返回 True，由调用方去掉采样参数重试一次。"""
        if response.status_code != 400 or "temperature" not in payload:
            return False
        body = response.text.lower()
        if "temperature" not in body and "top_p" not in body and "unsupported" not in body:
            return False
        self._no_sampling.add((provider.base_url, payload.get("model", "")))
        logger.info("model %s rejects sampling parameters, retry without them", payload.get("model"))
        return True

    async def _post(self, provider: ProviderConfig, path: str, payload: dict,
                    timeout: float | None = None) -> httpx.Response:
        """POST JSON 并检查状态码。"""
        try:
            response = await self._send(provider, path, payload, timeout)
            if self._remember_no_sampling(provider, payload, response):
                response = await self._send(provider, path, _without_sampling(payload), timeout)
            response.raise_for_status()
            return response
        except httpx.HTTPError as exc:
            raise LLMError(self._describe(exc, timeout), _status(exc)) from exc

    def _describe(self, exc: httpx.HTTPError, timeout: float | None) -> str:
        """httpx 的超时异常没有文字说明（str 为空），单独写清楚。"""
        if isinstance(exc, httpx.TimeoutException):
            seconds = timeout or self._settings.llm_timeout_seconds
            return f"模型服务 {seconds:g} 秒内没有响应（服务或中转站可能拥堵，请稍后重试）"
        if isinstance(exc, httpx.HTTPStatusError) and exc.response.status_code == 429:
            return "模型服务限流（429）：请求太频繁或额度已用完，请稍后再试"
        return f"模型服务调用失败: {str(exc) or exc.__class__.__name__}"

    async def _send(self, provider: ProviderConfig, path: str, payload: dict, timeout: float | None):
        return await self._pool.client().post(
            provider.base_url + path, json=payload, headers=_headers(provider),
            timeout=timeout or self._settings.llm_timeout_seconds)

    async def _sse(self, provider: ProviderConfig, path: str, payload: dict,
                   timeout: float | None = None) -> AsyncIterator[dict]:
        """POST 一个流式请求，逐个产出 ``data:`` 行解析出的 JSON（``[DONE]`` 处结束）。"""
        try:
            for attempt in range(2):
                async with self._pool.client().stream(
                        "POST", provider.base_url + path, json=payload,
                        headers={**_headers(provider), "Accept": "text/event-stream"},
                        timeout=timeout or self._settings.llm_timeout_seconds) as response:
                    if response.status_code >= 400:
                        await response.aread()
                        if attempt == 0 and self._remember_no_sampling(provider, payload, response):
                            payload = _without_sampling(payload)
                            continue
                        response.raise_for_status()
                    # 上游 SSE：只关心 "data:" 行；空行是帧分隔，": " 开头的是心跳注释，"event:" 行的类型 data 里也有
                    async for line in response.aiter_lines():
                        if not line.startswith("data:"):
                            continue
                        data = line[len("data:"):].strip()
                        # Chat Completions 约定的流结束标记，不是 JSON
                        if data == "[DONE]":
                            return
                        try:
                            yield json.loads(data)
                        except json.JSONDecodeError:
                            continue
                    return
        except httpx.HTTPError as exc:
            raise LLMError(self._describe(exc, timeout), _status(exc)) from exc


def _status(exc: httpx.HTTPError) -> int | None:
    return exc.response.status_code if isinstance(exc, httpx.HTTPStatusError) else None


def _headers(provider: ProviderConfig) -> dict:
    return {"Authorization": f"Bearer {provider.api_key}", "Content-Type": "application/json"}


def _without_sampling(payload: dict) -> dict:
    return {key: value for key, value in payload.items() if key not in ("temperature", "top_p")}


def _chat_messages(messages: list[dict]) -> list[dict]:
    """与协议无关的对话记录 -> Chat Completions 的 messages（工具调用挂在 assistant 消息上，结果是 tool 消息）。"""
    out: list[dict] = []
    for message in messages:
        kind = message.get("type")
        if kind == "tool_calls":
            out.append({"role": "assistant", "content": None, "tool_calls": [
                {"id": call.call_id, "type": "function",
                 "function": {"name": call.name, "arguments": json.dumps(call.arguments, ensure_ascii=False)}}
                for call in message["calls"]]})
        elif kind == "tool_result":
            out.append({"role": "tool", "tool_call_id": message["call_id"], "content": message["content"]})
        else:
            out.append({"role": message["role"], "content": message.get("content") or ""})
    return out


def _responses_input(messages: list[dict]) -> list[dict]:
    """与协议无关的对话记录 -> Responses 的 input（工具调用是 function_call 项，结果是 function_call_output 项）。"""
    out: list[dict] = []
    for message in messages:
        kind = message.get("type")
        if kind == "tool_calls":
            out.extend({"type": "function_call", "call_id": call.call_id, "name": call.name,
                        "arguments": json.dumps(call.arguments, ensure_ascii=False)} for call in message["calls"])
        elif kind == "tool_result":
            out.append({"type": "function_call_output", "call_id": message["call_id"], "output": message["content"]})
        else:
            # system / user / assistant 消息原样放进 input；系统提示词不用 instructions 字段
            out.append({"role": message["role"], "content": message.get("content") or ""})
    return out


def _responses_payload(messages: list[dict], model: str, tools: list[dict] | None, sampling: dict) -> dict:
    """对话记录和 Chat Completions 格式的工具 -> Responses 请求体（按 Codex 的形态，见模块说明）。"""
    payload = {
        "model": model,
        "input": _responses_input(messages),
        "stream": True,
        "store": False,
        **sampling,
    }
    if tools:
        payload["tools"] = [_responses_tool(tool) for tool in tools]
        payload["tool_choice"] = "auto"
        payload["parallel_tool_calls"] = False
    return payload


def _responses_tool(tool: dict) -> dict:
    """``{"type": "function", "function": {...}}`` -> ``{"type": "function", "name": ..., "strict": False}``。"""
    function = tool.get("function") or tool
    return {"type": "function", "name": function["name"], "description": function.get("description", ""),
            "parameters": function.get("parameters") or {"type": "object", "properties": {}}, "strict": False}


def _parse_arguments(arguments) -> dict:
    """函数参数：协议里是 JSON 字符串，个别兼容服务商直接给对象，两种都接受；非法时为空字典。"""
    if isinstance(arguments, str):
        try:
            arguments = json.loads(arguments) if arguments.strip() else {}
        except json.JSONDecodeError:
            arguments = {}
    return arguments if isinstance(arguments, dict) else {}


def _parse_tool_calls(raw) -> list[ToolCall]:
    """解析 Chat Completions 的 ``message.tool_calls``；结构不对的条目跳过而不是整体失败——
    规划器还能退回 JSON 行解析或离线路由。"""
    calls: list[ToolCall] = []
    if not isinstance(raw, list):
        return calls
    for item in raw:
        function = item.get("function") if isinstance(item, dict) else None
        if not isinstance(function, dict) or not function.get("name"):
            continue
        calls.append(ToolCall(str(function["name"]), _parse_arguments(function.get("arguments"))))
    return calls
