"""离线意图路由用到的参数抽取：从中文问题里取天数、条数、文档状态、文档关键词。

链路位置：``tools.TOOL_REGISTRY`` 中各工具的 ``extract_args`` 调用这里的函数，
``planner.route_offline`` 在离线模式（或模型规划失败）时用它们给工具填参数。

全部是纯函数、只依赖正则：离线模式没有模型可用，规则必须可预测、可单测。
覆盖不到的说法退回各参数的默认值，而不是猜。
"""
from __future__ import annotations

import datetime as _dt
import re

from app.utils.text import tokenize

# 中文数字（一~九十九，含"两"）或阿拉伯数字
_NUM = r"[0-9]+|[一二两三四五六七八九十]+"
_DIGITS = {"一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}

# "近3天 / 最近一周 / 过去两个月 / 这10天"；单位决定倍数
_DAYS_RELATIVE = re.compile(rf"(?:最近|近|过去|这|前)\s*({_NUM})\s*(天|日|周|星期|个月|月)")
# "3天内 / 七天以来"
_DAYS_WITHIN = re.compile(rf"({_NUM})\s*(天|日)\s*(?:内|以内|以来)")
_UNIT_DAYS = {"天": 1, "日": 1, "周": 7, "星期": 7, "个月": 30, "月": 30}

# "最近5条 / 前三个 / 近10次"
_LIMIT = re.compile(rf"(?:最近|近|前|最新)\s*({_NUM})\s*(?:条|个|次|篇|份|场|轮)")

# 状态词按优先级排列：先判断失败，否则"没解析成功"会被"成功"误判为 READY
_STATUS_RULES: tuple[tuple[str, re.Pattern], ...] = (
    ("FAILED", re.compile(r"失败|没.{0,3}成功|未.{0,3}成功|出错|报错|异常")),
    ("PENDING", re.compile(r"排队|等待|待解析|未解析|没解析|没有解析|还没开始")),
    ("PROCESSING", re.compile(r"解析中|处理中|正在解析|正在处理|进行中")),
    ("READY", re.compile(r"完成|成功|就绪|已解析|可用")),
)

# 书名号优先，其次各种引号；书名号是用户指名文档最明确的写法
_QUOTED = (
    re.compile(r"《([^》]{1,60})》"),
    re.compile(r"“([^”]{1,60})”"),
    re.compile(r"「([^」]{1,60})」"),
    re.compile(r"\"([^\"]{1,60})\""),
    re.compile(r"'([^']{1,60})'"),
)

# 抽取兜底关键词时去掉的口语词，剩下的才可能是文档主题
_STOPWORDS = {
    "我", "我的", "你", "帮", "帮我", "一下", "找", "找找", "查", "查查", "查找", "搜索", "搜", "文档",
    "文件", "资料", "哪份", "哪个", "哪篇", "有", "有没有", "没有", "关于", "的", "了", "吗", "呢",
    "请", "在", "是", "哪", "里", "相关", "看看", "一份", "那份", "讲", "提到",
}


def cn_number(text: str) -> int | None:
    """解析阿拉伯数字或一~九十九的中文数字；无法解析返回 None。"""
    text = text.strip()
    if not text:
        return None
    if text.isdigit():
        return int(text)
    if text == "十":
        return 10
    if "十" in text:
        head, _, tail = text.partition("十")
        tens = _DIGITS.get(head, 1) if head else 1
        if head and head not in _DIGITS:
            return None
        ones = _DIGITS.get(tail, 0) if tail else 0
        if tail and tail not in _DIGITS:
            return None
        return tens * 10 + ones
    if len(text) == 1 and text in _DIGITS:
        return _DIGITS[text]
    return None


def parse_days(question: str, default: int = 7, today: _dt.date | None = None) -> int:
    """从问题中提取统计天数，结果夹在 1~30（Java 用量接口的允许范围）。

    支持：近3天、最近一周、最近两周、过去一个月、本月/这个月（按今天是几号计）、
    本周/这周（7）、今天（1）、3天内。都没有命中时返回 ``default``。
    """
    days: int | None = None
    match = _DAYS_RELATIVE.search(question) or _DAYS_WITHIN.search(question)
    if match:
        number = cn_number(match.group(1))
        unit = match.group(2) if match.re is _DAYS_RELATIVE else "天"
        if number:
            days = number * _UNIT_DAYS[unit]
    elif re.search(r"本月|这个月|当月|这月", question):
        # "本月"按自然月算：1 号到今天，而不是固定 30 天，与额度按月结算的口径一致
        days = (today or _dt.date.today()).day
    elif re.search(r"本周|这周|这一周|这星期|一周|一星期|上周", question):
        days = 7
    elif re.search(r"上个月|上月", question):
        days = 30
    elif re.search(r"今天|今日", question):
        days = 1
    if days is None:
        days = default
    return max(1, min(days, 30))


def parse_limit(question: str, default: int = 5, upper: int = 20) -> int:
    """从"最近5条 / 前三个"等说法中提取条数，夹在 1~upper；未命中返回 ``default``。"""
    match = _LIMIT.search(question)
    if match:
        number = cn_number(match.group(1))
        if number:
            return max(1, min(number, upper))
    return default


def parse_status(question: str) -> str | None:
    """把"失败 / 解析中 / 排队 / 完成"映射为 Java 文档状态枚举；未提到状态返回 None（不过滤）。"""
    for status, pattern in _STATUS_RULES:
        if pattern.search(question):
            return status
    return None


def parse_quoted(question: str) -> str | None:
    """取书名号或引号中的内容，作为用户明确指定的文档名；没有返回 None。"""
    for pattern in _QUOTED:
        match = pattern.search(question)
        if match and match.group(1).strip():
            return match.group(1).strip()
    return None


def parse_doc_keyword(question: str) -> str:
    """document_lookup 的关键词：优先书名号/引号内容，否则取去掉口语词后的前 4 个词。"""
    quoted = parse_quoted(question)
    if quoted:
        return quoted
    words = [word for word in tokenize(question) if word not in _STOPWORDS and len(word) > 1]
    return " ".join(words[:4]) or question[:20]
