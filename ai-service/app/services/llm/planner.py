"""工具规划。

链路位置：Agent 主循环每一步调用 ``ToolPlanner.next_action``，决定是否调用工具、调用哪个。

三级降级：
1. 在线：OpenAI 兼容 function calling（``tools`` + ``tool_choice=auto``），模型直接给出函数调用；
2. 模型没有返回 tool_calls（服务商不支持或模型选择输出文本）：按约定解析一行 JSON；
3. 离线或模型调用出错：``route_offline`` 按工具注册表里的关键词/正则打分路由。
三条路径返回同样的 ``{"tool", "arguments"}`` 结构，Agent 主循环不需要分支。
"""
from __future__ import annotations

import json
import logging
import re

from app.services.llm.openai_compat import OpenAICompatClient
from app.services.prompts import build_planner_prompt
from app.services.tools import TOOL_REGISTRY, ToolSpec, score_tool

logger = logging.getLogger(__name__)

# 贪婪匹配第一个 "{" 到最后一个 "}"，容忍模型在 JSON 前后夹带说明文字
_JSON_OBJECT = re.compile(r"\{.*\}", re.DOTALL)
# 离线路由的触发阈值：一个关键词或正则命中记 2 分，仅辅助提示（如"最近一周"）命中只有 1 分，
# 不足以单独触发工具——否则"最近一周有哪些文档解析失败"会顺带查一次用量
_MIN_SCORE = 2


def route_offline(question: str, available: list[str] | set[str], executed: list[str] | set[str],
                  has_context: bool, has_kb: bool = True, searched: bool = False) -> dict | None:
    """离线意图路由：给每个可用且未执行的工具打分，返回得分最高的一个动作。

    排序：得分高者优先；同分时问题中先被提到的优先（"先问额度再问文档"就按这个顺序执行）；
    仍相同时按注册表顺序。Agent 主循环每一步调用一次，多意图问题自然拆成多步执行。

    knowledge_search 是兜底：只有有可检索的知识库、还没有检索资料，且问题没有命中任何账户/文档类意图时才触发——
    "我的额度还剩多少"这类问题去知识库里检索只会带回无关片段。
    已经用原问题检索过（searched）就不再触发：离线没有改写能力，再检索一次只是同一批词的重复查询，
    结果必然相同，还会在执行过程里多出一个误导性的步骤。

    Args:
        question: 用户问题。
        available: 本轮允许的工具。
        executed: 本轮已执行过的工具。
        has_context: 是否已经检索到资料。
        has_kb: 有没有可检索的知识库（绑定的那个，或没有绑定时可读的全部知识库）。
        searched: Agent 是否已经用原问题检索过知识库（无论命中与否）。

    Returns:
        ``{"tool": 名称, "arguments": {...}}``，无需调用工具时返回 None。
    """
    available = set(available)
    executed = set(executed)
    best: tuple[tuple[int, int, int], ToolSpec] | None = None
    matched_specific = False
    for order, spec in enumerate(TOOL_REGISTRY.values()):
        if spec.name == "knowledge_search":
            continue
        score, first = score_tool(spec, question)
        if score < _MIN_SCORE:
            continue
        # 已执行的工具也算"命中意图"：它们说明问题本身是账户类问题，不该再落到知识库检索
        matched_specific = True
        if spec.name not in available or spec.name in executed:
            continue
        rank = (-score, first, order)
        if best is None or rank < best[0]:
            best = (rank, spec)

    if best is not None:
        spec = best[1]
        return {"tool": spec.name, "arguments": spec.extract_args(question)}

    search = TOOL_REGISTRY["knowledge_search"]
    if (search.name in available and search.name not in executed and has_kb
            and not has_context and not searched and not matched_specific):
        return {"tool": search.name, "arguments": search.extract_args(question)}
    return None


class ToolPlanner:
    """决定下一步调用什么工具。

    每轮问答新建一个实例。唯一的内部状态是 ``_pending``：模型一次返回多个函数调用（并行调用）时，
    后面几个先缓存起来，下一步直接取用，省掉一次模型往返；已执行工具等信息仍由调用方每次传入。
    """

    def __init__(self, llm: OpenAICompatClient, model: str):
        self._llm = llm
        self._model = model
        self._pending: list[dict] = []
        # 本轮规划请求遇到限流或超时后不再请求模型
        self._offline = False

    async def next_action(self, question: str, available: list[str], executed: list[str],
                          has_context: bool, history_notes: list[str], has_kb: bool = True,
                          searched: bool = False) -> dict | None:
        """返回下一步动作 ``{"tool": ..., "arguments": {...}}``，不需要工具时返回 None。

        Args:
            question: 用户问题。
            available: 本轮允许的工具。
            executed: 已执行过的工具。
            has_context: 是否已有检索资料。
            history_notes: 已执行工具的结果摘要，帮助模型判断是否还需要继续。
            has_kb: 有没有可检索的知识库，离线路由据此决定是否兜底检索。
            searched: 是否已经用原问题检索过知识库。在线模型据此判断要不要换个说法再检索，离线路由则不再重复检索。

        模型返回的工具不在 available 中或已执行过，一律视为"无需工具"；
        模型调用异常时退回离线路由，不向上抛。
        """
        if not self._llm.available or self._offline:
            return route_offline(question, available, executed, has_context, has_kb, searched)

        candidates = [name for name in available if name in TOOL_REGISTRY and name not in executed]
        # 先消费上一步模型一次性给出的其余调用
        while self._pending:
            action = self._pending.pop(0)
            if action["tool"] in candidates:
                return action
        if not candidates:
            return None

        specs = [TOOL_REGISTRY[name] for name in candidates]
        prompt = (
            f"用户问题：{question}\n"
            f"可用工具：{', '.join(candidates)}\n"
            f"已执行工具：{', '.join(executed) or '无'}\n"
            f"已用原问题检索知识库：{'是' if searched else '否'}\n"
            f"已获得资料：{'是' if has_context else '否'}\n"
            f"工具执行记录：{'; '.join(history_notes) if history_notes else '无'}\n"
            "请判断下一步。"
        )
        try:
            # temperature=0：规划需要确定性输出；max_tokens=300 足够一次函数调用或一行 JSON
            result = await self._llm.chat(
                [{"role": "system", "content": build_planner_prompt(specs)},
                 {"role": "user", "content": prompt}],
                model=self._model, temperature=0.0, top_p=1.0, max_tokens=300,
                tools=[spec.function_schema() for spec in specs])
        except Exception as exc:  # noqa: BLE001
            logger.warning("planner failed, fallback to offline routing: %s", exc)
            # 限流、超时：之后的规划请求同样会失败，本轮余下的步骤都按关键词路由，不再请求模型
            if not getattr(exc, "unsupported", True):
                self._offline = True
            return route_offline(question, available, executed, has_context, has_kb, searched)

        if result.tool_calls:
            # 白名单二次校验：模型输出不可信，不能让它调用未启用或已调用过的工具
            actions = []
            for call in result.tool_calls:
                if call.name in candidates and all(item["tool"] != call.name for item in actions):
                    actions.append({"tool": call.name, "arguments": call.arguments})
            if not actions:
                return None
            self._pending = actions[1:]
            return actions[0]

        action = _parse_action(result.content)
        if action and action.get("tool") in candidates:
            return action
        return None


def _parse_action(content: str) -> dict | None:
    """从模型输出中解析动作，解析失败或 ``tool`` 为空时返回 None。

    arguments 不是对象时替换为空字典，交给工具自己做必填校验。
    """
    content = content.strip()
    # 模型不守规矩时会包一层 ```json ... ```，先剥掉围栏
    if content.startswith("```"):
        content = re.sub(r"^```(?:json)?|```$", "", content, flags=re.MULTILINE).strip()
    match = _JSON_OBJECT.search(content)
    if not match:
        return None
    try:
        data = json.loads(match.group(0))
    except json.JSONDecodeError:
        return None
    if not isinstance(data, dict):
        return None
    tool = data.get("tool")
    if not tool:
        return None
    arguments = data.get("arguments") or {}
    if not isinstance(arguments, dict):
        arguments = {}
    return {"tool": tool, "arguments": arguments}
