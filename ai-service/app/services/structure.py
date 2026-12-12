"""结构感知切分：先把全文识别成章节树，再按节递归切分，每个切片都带上所属章节的完整路径。

链路位置：抽取（``extract.py``）-> 版面清洗（``layout.py``，仅 PDF / OCR）-> 本模块 -> 向量化 -> 写索引。
旧的切法（``chunker.split_text``：按字数贪心合并，只保留最近的一个标题）仍保留，``CHUNK_STRATEGY=legacy`` 时使用。

**为什么不能按字数切**：按 700 字凑满一片，切点落在哪里全凭字数——一条规定被拦腰切开，后半段不知道自己属于哪一条
（"处置：查看慢查询"是哪种故障的处置？）；PDF 的页眉页脚、目录混进切片；一片里还会混着上一章的结尾和下一章的开头。

**切法**：
1. **识别结构**：Markdown / Word 的标题样式；没有标题样式时（PDF、TXT）按中文文档的编号识别——
   第X章 / 第X节 / 第X条、一、、（一）、1 / 1.1 / 1.1.1，以及"前后是空行的短行"（FAQ 的分类标题）。
   编号行要短、末尾没有句末标点才算标题（"3.1.1 检查导轨……。"是条目，不是标题）；
   层级按编号格式第一次出现的先后用栈维护，"一、"下面出现"（一）"就自动嵌套一层。识别不出结构的整篇当成一节。
2. **按节切**：切点只落在节与节的边界上。同一个上级下，整节放得下的相邻小节按顺序打包到约 600 字
   （各自保留标题）；整章放得下就整章一片，不和别的章拼；一节太长时按"段落 -> 句子 -> 硬切"往下切，
   同一节内的相邻片带一句重叠。
   **为什么打包而不是一节一片**：评测（``tests/chunk_eval.py``）里一节一片平均只有两百来字，
   检索的相关性闸门要求切片覆盖问题的主题词，太短的切片覆盖不到，召回反而比旧切法差；
   打包到和旧切法差不多大之后，长文档 Hit@3 从 70% 升到 85%，而且没有一节被切断。
3. **按内容类型切**：表格按行分组、每组带表头；问答（"问：/答："、"Q1："）一问一答一片；代码块不拆开。
4. **章节路径**：每片第一行是"# 第三章 差旅费 > 第九条 住宿标准"，参与向量和关键词检索，本地重排把它当标题上下文——
   "住宿标准"四个字即使不在正文里，这一片也检索得到；引用时读的人也一眼知道这段出自哪一条。
   写成 Markdown 标题是因为下游按 ``#`` 认标题（拆句时标题行不当答案句，表格行带上最近的标题）。
"""
from __future__ import annotations

import re
from dataclasses import dataclass, field

from app.services.layout import clean_layout
from app.utils.text import normalize_text

#: 章节路径各层之间的分隔符
PATH_SEPARATOR = " > "

_MD_HEADING = re.compile(r"^(#{1,6})\s+(\S.*)$")
_SENTENCE_END_CHARS = "。！？!?；;"
_SENTENCE_SPLIT = re.compile(r"(?<=[。！？!?；;])\s*")
_TABLE_SEPARATOR = re.compile(r"^\|?\s*:?-{3,}")
#: 编号标题的几种格式（家族名, 正则）。顺序决定匹配优先级，不决定层级——层级按文档里第一次出现的先后确定
_NUMBERED = [
    ("chapter", re.compile(r"^(第[一二三四五六七八九十百零\d]+[章编]|第[一二三四五六七八九十百零\d]+部分)(\s*)(.*)$")),
    ("section", re.compile(r"^(第[一二三四五六七八九十百零\d]+节)(\s*)(.*)$")),
    ("article", re.compile(r"^(第[一二三四五六七八九十百零\d]+条)(\s*)(.*)$")),
    ("cn", re.compile(r"^([一二三四五六七八九十]+[、.])(\s*)(.*)$")),
    ("cn_paren", re.compile(r"^([(（][一二三四五六七八九十]+[)）])(\s*)(.*)$")),
    ("num", re.compile(r"^(\d{1,2}(?:\.\d{1,2}){0,3})(?![\d%])(\s+|(?=[一-鿿]))(.*)$")),
    # "1.如何联系 IT"、"1、总则"、"1. 设备全景监测"：数字后面跟点或顿号（"1.1"已被上一条匹配走）
    ("num_dot", re.compile(r"^(\d{1,2}[.、．])(?!\d)(\s*)(.*)$")),
]
#: 问答：问题行的开头
_QUESTION = re.compile(r"^(问[:：]|问题[:：]|Q\d*[:：.、]|Q\d+\s)")
#: 紧跟在"第X条"后面、说明这是引用而不是标题的字词
_REFERENCE = re.compile(r"^(的|所|规定|约定|中|之|以|至|和|与|或|及|项|款|第|等|列|述|要求|执行|处理|办理|[、,，。；;])")
#: 标题最长多少字（编号之后的文字）
_HEADING_MAX = 30


@dataclass
class _Block:
    """切分的最小单位：一段正文、一张表格、一组问答或一个代码块。"""

    text: str
    kind: str = "text"  # text / table / qa / code


@dataclass
class _Section:
    title: str
    level: int
    blocks: list[_Block] = field(default_factory=list)
    children: list["_Section"] = field(default_factory=list)


# ====================================================================== 入口


def split_structured(text: str, size: int = 700, overlap: int = 100, pack: int | None = None) -> list[str]:
    """结构感知切分，返回切片文本列表（第一行是章节路径；没有识别到结构的文档没有路径行）。

    Args:
        text: 抽取出的全文（PDF 页之间带换页符）。
        size: 切片上限（字符，含路径行），小于 200 按 200 处理。
        overlap: 同一节内相邻切片的重叠上限（整句），限制在 ``[0, size // 3]``。
        pack: 同一上级下相邻的完整小节打包到多少字为止，默认 ``size`` 的 85%（留出余量，见 ``_emit``）。
    """
    text = normalize_text(clean_layout(text))
    if not text:
        return []
    size = max(200, size)
    overlap = max(0, min(overlap, size // 3))
    pack = min(size, pack or int(size * 0.85))
    root = parse(text)
    chunks: list[str] = []
    _emit(root, [], size, overlap, pack, chunks)
    return [chunk for chunk in chunks if chunk.strip()]


def parse(text: str) -> _Section:
    """全文 -> 章节树。根节点 level 0；文档标题（第一行的短行、或唯一的一级 Markdown 标题）不进入路径。"""
    lines = text.split("\n")
    markdown = sum(1 for line in lines if _MD_HEADING.match(line.strip())) >= 2
    root = _Section("", 0)
    stack: list[_Section] = [root]
    families: list[str] = []  # 编号家族的层级顺序（第一次出现的先后）
    paragraph: list[str] = []
    qa: list[str] = []
    in_code = False
    code: list[str] = []
    table: list[str] = []

    def current() -> _Section:
        return stack[-1]

    def flush_paragraph():
        if paragraph:
            current().blocks.append(_Block("\n".join(paragraph)))
            paragraph.clear()

    def flush_qa():
        if qa:
            current().blocks.append(_Block("\n".join(qa), "qa"))
            qa.clear()

    def flush_table():
        if table:
            current().blocks.append(_Block("\n".join(table), "table"))
            table.clear()

    def flush_all():
        flush_paragraph()
        flush_qa()
        flush_table()

    def open_section(title: str, level: int):
        flush_all()
        while len(stack) > 1 and stack[-1].level >= level:
            stack.pop()
        section = _Section(title, level)
        stack[-1].children.append(section)
        stack.append(section)

    title_taken = False
    for index, raw in enumerate(lines):
        line = raw.strip()
        if line.startswith("```"):
            if in_code:
                code.append(line)
                current().blocks.append(_Block("\n".join(code), "code"))
                code.clear()
                in_code = False
            else:
                flush_all()
                in_code = True
                code.append(line)
            continue
        if in_code:
            code.append(raw.rstrip())
            continue
        if line.startswith("|"):
            flush_paragraph()
            flush_qa()
            table.append(line)
            continue
        flush_table()
        if not line:
            flush_paragraph()
            continue

        # ---------------------------------------------------------- 标题
        if markdown:
            match = _MD_HEADING.match(line)
            if match:
                level = len(match.group(1))
                if level == 1 and not title_taken and not root.children and not root.blocks:
                    title_taken = True  # 文档标题：不进入路径（试过放进路径，检索没有提升）
                    continue
                open_section(match.group(2).strip(), level)
                continue
        else:
            heading = _numbered_heading(line)
            if heading is not None:
                family, title, rest = heading
                if family in families:
                    del families[families.index(family) + 1:]
                else:
                    families.append(family)
                open_section(title, families.index(family) + 1)
                if rest:
                    paragraph.append(rest)
                continue
            if not title_taken and index == _first_nonblank(lines) and _plain_title(line):
                title_taken = True
                continue
            if _plain_heading(lines, index):
                # 分类标题（FAQ 的"账号与密码"）：比所有编号层级都高一层；没有编号家族时就是第一层
                if "plain" not in families:
                    families.insert(0, "plain")
                del families[1:]
                open_section(line, 1)
                continue

        # ---------------------------------------------------------- 问答
        if _QUESTION.match(line):
            flush_paragraph()
            flush_qa()
            qa.append(line)
            continue
        if qa:
            qa.append(line)
            continue
        # 编号条目 / 列表项单独成段：长的一节按段切时，条目不会被从中间断开
        if paragraph and _is_item(line):
            flush_paragraph()
        paragraph.append(line)
    if in_code and code:
        current().blocks.append(_Block("\n".join(code), "code"))
    flush_all()
    return root


# ====================================================================== 标题识别


def _numbered_heading(line: str) -> tuple[str, str, str] | None:
    """编号标题 -> (家族, 标题文字, 同一行里标题后面的正文)；不是标题返回 None。

    "第X条"总是一个条款的开始：后面是短标题就是标题（"第九条 住宿标准"），后面直接是正文时标题只取"第九条"。
    其他编号要求短、末尾没有句末标点：太长或以句号结尾的是正文条目，不是标题。
    """
    for family, pattern in _NUMBERED:
        match = pattern.match(line)
        if not match:
            continue
        number, gap, rest = match.group(1), match.group(2), match.group(3).strip()
        if family in ("chapter", "section", "article") and not gap and _REFERENCE.match(rest):
            # 编号后面紧跟"的 / 所 / 规定 / 第……"：这是正文在引用条款（"第二十四条规定的情形""第三条所称"），不是标题
            return None
        if family in ("num", "num_dot") and not rest:
            return None
        if family == "num":
            # 1 / 1.1 / 1.1.1 是三个不同的层级：按点的个数区分家族
            family = f"num{number.count('.') + 1}"
        if family == "article":
            if rest and len(rest) <= _HEADING_MAX and rest[-1] not in _SENTENCE_END_CHARS + ",，:：":
                return family, f"{number} {rest}", ""
            return family, number, rest
        if len(rest) <= _HEADING_MAX and (not rest or rest[-1] not in _SENTENCE_END_CHARS + ",，:：") \
                and not re.search(r"[，,。；;]", rest):
            return family, f"{number} {rest}".strip(), ""
        return None
    return None


def _plain_title(line: str) -> bool:
    """文档第一行是短标题（没有编号、没有句末标点）。"""
    return 2 <= len(line) <= 40 and line[-1] not in _SENTENCE_END_CHARS + ",，:：" and not _QUESTION.match(line)


def _plain_heading(lines: list[str], index: int) -> bool:
    """没有编号的分类标题：短行、前一行是空行（或文首）、后一行是空行或问题行、本身不是问答 / 条目。"""
    line = lines[index].strip()
    if not (2 <= len(line) <= 20) or line[-1] in _SENTENCE_END_CHARS + ",，:：" or _QUESTION.match(line):
        return False
    if re.search(r"[，,。；;:：]", line) or _is_item(line):
        return False
    before = lines[index - 1].strip() if index > 0 else ""
    after = next((l.strip() for l in lines[index + 1:] if l.strip()), "")
    after_blank = index + 1 < len(lines) and not lines[index + 1].strip()
    return not before and (after_blank or bool(_QUESTION.match(after))) and bool(after)


_ITEM = re.compile(r"^([(（][一二三四五六七八九十\d]+[)）]|\d+(\.\d+)*[、.．]?\s|[①-⑳]|[-•·*]\s|\d+[、.)）])")


def _is_item(line: str) -> bool:
    return bool(_ITEM.match(line)) or bool(_QUESTION.match(line))


def _first_nonblank(lines: list[str]) -> int:
    return next((i for i, line in enumerate(lines) if line.strip()), -1)


# ====================================================================== 切分


def _emit(section: _Section, path: list[str], size: int, overlap: int, pack: int, out: list[str]) -> None:
    """深度优先切一节：本节自己的正文（在子节之前）-> 子节。

    同一个上级下，**整节放得下**的相邻小节（连同本节开头的正文）按顺序打包，凑到 ``pack`` 字为止：
    打包只发生在节与节的边界上，任何一节都不会被切开、也不会和别的上级下的内容拼在一起；
    包里只有一节时路径到这一节，有好几节时路径到上一级、各节标题保留在正文里。
    放不下的节单独往下递归。
    """
    own_path = path + [section.title] if section.title else path
    room = pack - (len(_header(own_path)) + 1 if own_path else 0)
    # 待打包的内容：(文字, 对应的小节；本节自己的正文为 None)
    pending: list[tuple[str, _Section | None]] = []

    def flush() -> None:
        if len(pending) == 1 and pending[0][1] is not None:
            child = pending[0][1]
            child_path = own_path + [child.title]
            # 整节一片：标题已经在路径行里，正文不再重复
            body = "\n".join([block.text for block in child.blocks] + [_flatten(c) for c in child.children])
            if len(_header(child_path)) + 1 + len(body) <= size:
                out.append(f"{_header(child_path)}\n{body}")
            else:
                _emit(child, own_path, size, overlap, pack, out)
        elif pending:
            body = "\n".join(text for text, _ in pending)
            out.append(f"{_header(own_path)}\n{body}" if own_path else body)
        pending.clear()

    if section.blocks:
        intro = "\n".join(block.text for block in section.blocks)
        if len(intro) <= room:
            pending.append((intro, None))
        else:
            out.extend(_split_blocks(section.blocks, own_path, size, overlap))
    for child in section.children:
        text = _flatten(child)
        if len(text) > room:
            flush()
            _emit(child, own_path, size, overlap, pack, out)
            continue
        # 有下级的节（整章）放得下也单独成片，不和别的章拼在一起
        if child.children or (pending and sum(len(t) + 1 for t, _ in pending) + len(text) > room):
            flush()
        pending.append((text, child))
        if child.children:
            flush()
    flush()


def _flatten(section: _Section, depth: int = 2) -> str:
    """小节的完整文字，打包进一片时用。标题写成 Markdown 标题（路径行是一级，包里的小节从二级往下）。"""
    parts = [f"{'#' * min(depth, 6)} {section.title}"] if section.title else []
    parts += [block.text for block in section.blocks]
    parts += [_flatten(child, depth + 1) for child in section.children]
    return "\n".join(parts)


def _header(path: list[str]) -> str:
    """切片第一行：章节路径，写成一级 Markdown 标题。

    下游按 ``#`` 认标题：重排和离线回答拆句时（``split_sentences``）标题行不算答案句，
    表格行前面带上最近的标题（"一、标准价格——专业版：3,600 元"）；去掉 ``#`` 这些上下文就丢了。
    """
    return f"# {PATH_SEPARATOR.join(path)}" if path else ""


def _split_blocks(blocks: list[_Block], path: list[str], size: int, overlap: int) -> list[str]:
    """一节的正文切成若干片：先按块贪心合并，块太大时按类型往下拆。每片第一行是章节路径。"""
    header = _header(path)
    room = size - (len(header) + 1 if header else 0)
    room = max(room, size // 2)
    pieces: list[tuple[str, bool]] = []  # (文字, 是否可以带重叠)
    for block in blocks:
        if len(block.text) <= room:
            pieces.append((block.text, block.kind == "text"))
        elif block.kind == "table":
            pieces.extend((piece, False) for piece in _split_table(block.text, room))
        elif block.kind == "qa":
            pieces.extend((piece, False) for piece in _split_qa(block.text, room))
        elif block.kind == "code":
            pieces.extend((piece, False) for piece in _split_lines(block.text, room))
        else:
            pieces.extend((piece, True) for piece in _split_sentences(block.text, room))

    chunks: list[str] = []
    buffer = ""
    buffer_overlappable = True
    for text, overlappable in pieces:
        if buffer and len(buffer) + 1 + len(text) > room:
            chunks.append(buffer)
            tail = _tail_sentence(buffer, overlap) if overlappable and buffer_overlappable else ""
            buffer = tail if tail and len(tail) + 1 + len(text) <= room else ""
        buffer = f"{buffer}\n{text}" if buffer else text
        buffer_overlappable = overlappable
    if buffer:
        chunks.append(buffer)
    return [f"{header}\n{chunk}" if header else chunk for chunk in chunks]


def _split_sentences(text: str, room: int) -> list[str]:
    """段落按句子贪心合并到 room 以内；单句超长时硬切。"""
    out: list[str] = []
    buffer = ""
    for sentence in (s.strip() for s in _SENTENCE_SPLIT.split(text)):
        if not sentence:
            continue
        if len(sentence) > room:
            if buffer:
                out.append(buffer)
                buffer = ""
            out.extend(sentence[i:i + room] for i in range(0, len(sentence), room))
            continue
        if buffer and len(buffer) + len(sentence) > room:
            out.append(buffer)
            buffer = ""
        buffer += sentence
    if buffer:
        out.append(buffer)
    return out


def _split_table(text: str, room: int) -> list[str]:
    """表格按行分组，每组都带表头（第一行 + 分隔行）。"""
    rows = text.split("\n")
    header = rows[:2] if len(rows) > 1 and _TABLE_SEPARATOR.match(rows[1]) else rows[:1]
    head = "\n".join(header)
    if len(head) >= room // 2:
        return _split_lines(text, room)
    out, current = [], head
    for row in rows[len(header):]:
        if len(current) + 1 + len(row) > room and current != head:
            out.append(current)
            current = head
        current = f"{current}\n{row}" if len(row) + len(head) + 1 <= room else current
        if len(row) + len(head) + 1 > room:
            out.extend(row[i:i + room] for i in range(0, len(row), room))
    if current != head:
        out.append(current)
    return out


def _split_qa(text: str, room: int) -> list[str]:
    """一组问答太长时，答案按句子拆，每片都带上问题。"""
    question, _, answer = text.partition("\n")
    if len(question) >= room // 2:
        return _split_sentences(text, room)
    return [f"{question}\n{part}" for part in _split_sentences(answer, room - len(question) - 1)]


def _split_lines(text: str, room: int) -> list[str]:
    """按行装箱（代码块、表头过长的表格）；单行超长时硬切。"""
    out, buffer = [], ""
    for line in text.split("\n"):
        while len(line) > room:
            if buffer:
                out.append(buffer)
                buffer = ""
            out.append(line[:room])
            line = line[room:]
        if buffer and len(buffer) + 1 + len(line) > room:
            out.append(buffer)
            buffer = ""
        buffer = f"{buffer}\n{line}" if buffer else line
    if buffer:
        out.append(buffer)
    return out


def _tail_sentence(text: str, overlap: int) -> str:
    """末尾不超过 overlap 字的最后一整句（同一节内相邻片的重叠）；没有合适的句子返回空串。"""
    if overlap <= 0:
        return ""
    sentences = [s for s in _SENTENCE_SPLIT.split(text.strip()) if s.strip()]
    if len(sentences) < 2:
        return ""
    tail = sentences[-1].strip()
    return tail if len(tail) <= overlap and not tail.startswith("|") else ""
