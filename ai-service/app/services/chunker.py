"""文本切块：旧的按字数贪心切分（``CHUNK_STRATEGY=legacy``），以及切分策略的统一入口 ``split_document``。
默认策略是结构感知切分，见 ``structure.py``。

链路位置：抽取（extract）-> 切块（本模块）-> 向量化（embedder）-> 写索引（index_store）。
切块粒度决定检索召回的最小单位，也决定引用片段的长短。

切法：先把全文拆成"块"（段落 / 表格），再拆成不超过 size 的单元，最后贪心合并成切片。三条规则：
1. **标题跟着下面的正文走**：Markdown 标题行（``#`` 开头）挂到紧随其后的段落或表格前面，
   不会落在上一片的末尾——否则下一片丢了"自己属于哪一章"，上一片末尾多一行无关的标题；
2. **重叠按整句带入**：相邻切片之间带上一片末尾的完整句子（总长不超过 overlap），
   不再机械截取最后 N 个字符，切片不会以半句话开头；
3. **表格每一片都带表头和所属章节标题**：超长表格按行拆，续表的每一片都带上表头行和分隔行，
   否则"| P7 | 31,000 | 40,000 |"这样的行没人看得懂每一列是什么；表格前面隔着一段说明文字时，
   章节标题挂在那段文字上，表格也要再带一次标题——"| 一线城市 | 600 元 |"里没有"住宿"两个字，
   不带标题时"上海住宿标准是多少"既检索不到、也抽不出这一行。表格片之间不做重叠（表头已经提供了上下文）。
"""
from __future__ import annotations

import re
from dataclasses import dataclass

from app.utils.text import normalize_text

# 零宽后行断言：在句末标点之后断开，标点本身留在前一句末尾
_SENTENCE_END = re.compile(r"(?<=[。！？!?；;])\s*")
_HEADING = re.compile(r"^#{1,6}\s+\S")
# Markdown 表格的分隔行：| --- | :---: |
_TABLE_SEPARATOR = re.compile(r"^\|?\s*:?-{3,}")


@dataclass(frozen=True)
class _Unit:
    """合并阶段的最小单元，长度不超过 size。

    Attributes:
        text: 单元文本。
        table: 是否表格片段；表格片段之间不带重叠。
    """

    text: str
    table: bool = False


#: 支持的切分策略，见 ``Settings.chunk_strategy``
STRATEGIES = ("structure", "legacy")


def prepare_text(text: str, strategy: str = "structure", paged: bool = False) -> str:
    """切分和全文检索共用的文本。

    ``structure``：PDF / OCR 文本先做版面清洗（去页眉页脚、页码、目录页，接回折行），回传 Java 的全文也用它，
    ES 关键词检索里不再有"内部制度 请勿外传"；``legacy``：保持旧行为，只把页与页之间的换页符去掉。
    ``paged`` 表示是 PDF / 扫描件（只有一页的 PDF 没有换页符，要靠它才会接回折行）。
    """
    if strategy == "legacy":
        return text.replace("\f", "")
    from app.services.layout import clean_layout

    return clean_layout(text, paged)


def split_document(text: str, size: int = 700, overlap: int = 100, strategy: str = "structure") -> list[str]:
    """按策略切分全文，解析和"重新切片"都走这里。未知的策略按 ``structure`` 处理。"""
    if strategy == "legacy":
        return split_text(prepare_text(text, strategy), size, overlap)
    from app.services.structure import split_structured

    return split_structured(text, size, overlap)


def split_text(text: str, size: int = 700, overlap: int = 100) -> list[str]:
    """结构感知的递归切块：段落 / 表格 -> 句子 / 表格行 -> 硬切，再贪心合并。

    目标不是"绝对均匀"，而是"尽量在语义边界处断开"，同时保证：
    - 每块非空、不超过 size；
    - 标题不会孤零零地出现在一片末尾；
    - 相邻块有不超过 overlap 字符的整句重叠，避免答案刚好被切在边界；
    - 拆开的表格每片都有表头；
    - 极端长句（无标点）不会造成死循环。

    Args:
        text: 原始全文，内部会先做 ``normalize_text``。
        size: 目标块长（字符），小于 200 时按 200 处理。
        overlap: 重叠字符数上限，被限制在 ``[0, size // 2]``。

    Returns:
        块列表，按原文顺序；空文本返回空列表。
    """
    text = normalize_text(text)
    if not text:
        return []
    size = max(200, size)
    # overlap 不超过 size 的一半，否则硬切步长过小，块数量会成倍膨胀
    overlap = max(0, min(overlap, size // 2))

    units: list[_Unit] = []
    for block, is_table in _blocks(text):
        units.extend(_table_units(block, size) if is_table else _text_units(block, size, overlap))
    return _merge(units, size, overlap)


# ------------------------------------------------------------------ 第一阶段：拆块


def _blocks(text: str) -> list[tuple[str, bool]]:
    """按行扫描，产出 (块文本, 是否表格)。

    标题行先暂存，挂到下一个段落或表格的开头；文末只剩标题时单独成块（内容不能丢）。
    空行分隔段落；连续的 ``|`` 开头的行是一张表格。
    """
    blocks: list[tuple[str, bool]] = []
    headings: list[str] = []
    paragraph: list[str] = []
    # 最近一个标题：表格前面隔着说明文字时，表格自己再带一次它所属的章节标题
    section = ""

    def emit(lines: list[str], is_table: bool) -> None:
        context = headings if headings or not is_table else ([section] if section else [])
        body = "\n".join(context + lines).strip()
        headings.clear()
        if body:
            blocks.append((body, is_table))

    lines = text.split("\n")
    i = 0
    while i < len(lines):
        line = lines[i].strip()
        if _HEADING.match(line):
            if paragraph:
                emit(paragraph, False)
                paragraph = []
            headings.append(line)
            section = line
        elif line.startswith("|"):
            if paragraph:
                emit(paragraph, False)
                paragraph = []
            rows = []
            while i < len(lines) and lines[i].strip().startswith("|"):
                rows.append(lines[i].strip())
                i += 1
            emit(rows, True)
            continue
        elif not line:
            if paragraph:
                emit(paragraph, False)
                paragraph = []
        else:
            paragraph.append(line)
        i += 1
    if paragraph or headings:
        emit(paragraph, False)
    return blocks


def _text_units(block: str, size: int, overlap: int) -> list[_Unit]:
    """段落：不超长整段保留；超长按句子拆；单句仍超长时硬切。

    标题行没有句末标点，按句子拆时天然和第一句粘在一起，不会被拆成单独的单元。
    """
    if len(block) <= size:
        return [_Unit(block)]
    units: list[_Unit] = []
    for sentence in _SENTENCE_END.split(block):
        sentence = sentence.strip()
        if not sentence:
            continue
        if len(sentence) <= size:
            units.append(_Unit(sentence))
        else:
            units.extend(_Unit(piece) for piece in _hard_split(sentence, size, overlap))
    return units


def _table_units(block: str, size: int) -> list[_Unit]:
    """表格：不超长整表保留；超长按行拆，每片都带表格前的标题和表头。"""
    if len(block) <= size:
        return [_Unit(block, table=True)]
    lines = block.split("\n")
    titles = [line for line in lines if _HEADING.match(line)]
    rows = [line for line in lines if line.startswith("|")]
    # 表头 = 第一行 + 分隔行；没有分隔行的"表格"只把第一行当表头
    header = rows[:2] if len(rows) > 1 and _TABLE_SEPARATOR.match(rows[1]) else rows[:1]
    body = rows[len(header):]
    # 续表每片都重复的部分：所属章节的最后一个标题 + 表头
    repeat = titles[-1:] + header
    # 重复部分本身就超长（极端情况）：退化为按行硬切，至少保证不超长、不丢内容
    if len("\n".join(repeat)) >= size // 2:
        return [_Unit(piece, table=True) for piece in _hard_split(block, size, 0)]

    units: list[_Unit] = []
    current = titles + header
    for row in body:
        if len(row) + len("\n".join(repeat)) + 1 > size:
            # 单行就装不下：先封当前片，再把这一行硬切（行内容不能丢）
            if len(current) > len(titles) + len(header):
                units.append(_Unit("\n".join(current), table=True))
            units.extend(_Unit(piece, table=True) for piece in _hard_split(row, size, 0))
            current = repeat[:]
            continue
        if len("\n".join(current + [row])) > size and len(current) > len(titles) + len(header):
            units.append(_Unit("\n".join(current), table=True))
            current = repeat[:]
        current.append(row)
    if len(current) > len(repeat):
        units.append(_Unit("\n".join(current), table=True))
    return units


def _hard_split(text: str, size: int, overlap: int) -> list[str]:
    """按固定窗口切无标点的超长句：窗口 size，步长 size - overlap，相邻片段重叠 overlap 个字符。"""
    pieces: list[str] = []
    # 步长至少为 1，overlap 被上游限制为 size // 2 时这里不会退化，但仍做兜底防止死循环
    step = max(1, size - overlap)
    for start in range(0, len(text), step):
        piece = text[start:start + size].strip()
        if piece:
            pieces.append(piece)
        # 当前窗口已覆盖到文本末尾就停，避免再产出一个完全落在重叠区里的尾片
        if start + size >= len(text):
            break
    return pieces


# ------------------------------------------------------------------ 第二阶段：合并


def _merge(units: list[_Unit], size: int, overlap: int) -> list[str]:
    """贪心合并相邻单元，装不下时封块；新块开头带上一块末尾的整句。

    不带重叠的情况：表格片（续表已经重复表头）、新块从一个新章节开始（上一章的句子放在新标题前面只是噪音）。
    """
    chunks: list[str] = []
    buffer = ""
    last_table = False
    for unit in units:
        sep = "\n" if buffer else ""
        if buffer and len(buffer) + len(sep) + len(unit.text) > size:
            chunks.append(buffer.strip())
            new_section = bool(_HEADING.match(unit.text))
            tail = "" if (unit.table or last_table or new_section) else _sentence_tail(buffer, overlap)
            # 带上重叠会超长时宁可放弃重叠，保证块长不超过 size
            buffer = tail if tail and len(tail) + 1 + len(unit.text) <= size else ""
            sep = "\n" if buffer else ""
        text = unit.text
        if unit.table and buffer:
            # 表格带的章节标题已经在本片里（和前面的说明文字在一起）时不再重复
            first, _, rest = text.partition("\n")
            if rest and _HEADING.match(first) and first in buffer.split("\n"):
                text = rest
        buffer = f"{buffer}{sep}{text}"
        last_table = unit.table
    if buffer.strip():
        chunks.append(buffer.strip())
    return [chunk for chunk in chunks if chunk]


def _sentence_tail(text: str, overlap: int) -> str:
    """text 末尾不超过 overlap 个字符的若干个完整句子；最后一句本身就超长时返回空串。

    在整段文本上找句子边界（句末标点之后、或文本开头），而不是按行：PDF 抽出的文本常在句子中间换行，
    按行取会从半句开始。重叠里不带标题行和表格行。
    """
    text = text.strip()
    if overlap <= 0 or not text:
        return ""
    starts = [0] + [m.end() for m in _SENTENCE_END.finditer(text) if m.end() < len(text)]
    for start in starts:
        tail = text[start:].strip()
        if not tail or len(tail) > overlap:
            continue
        lines = [line.strip() for line in tail.split("\n")]
        if any(_HEADING.match(line) or line.startswith("|") for line in lines):
            # 越往后越短，后面的候选仍可能不含标题 / 表格行，继续找
            continue
        return tail
    return ""
