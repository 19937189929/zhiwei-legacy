"""PDF / OCR 文本的版面清洗：页眉页脚、页码、目录页、被折行打断的句子。

链路位置：抽取（``extract.py``，PDF 页与页之间用换页符 ``\\f`` 分隔）-> 本模块 -> 结构识别与切分（``structure.py``）。
只处理带换页符的文本（PDF、扫描件 OCR 结果）；Markdown / DOCX / TXT 的换行是作者写的，不能拼接。

为什么要清洗：真实 PDF 每页都有页眉、页脚、页码，前面常有目录页。不清洗的话，
"内部制度 请勿外传"会混进每一片、干扰关键词检索；目录里的"第三章 差旅费 ...... 4"会被认成标题，
切出一堆没有内容的片；PDF 抽出的文本按版面宽度折行，一句话被拆在两行，结构识别会把下半句当成新段落。
"""
from __future__ import annotations

import re
from collections import Counter

PAGE_BREAK = "\f"
_NEWLINE = "\n"
#: 拼接折行时临时标记物理行的边界，判断"上一个物理行是否排满"要用
_JOIN = "\x00"

#: 页码行："第 3 页 共 12 页"、"- 3 -"、"3 / 12"、"Page 3"、单独的数字
_PAGE_NUMBER = re.compile(
    r"^(第\s*\d+\s*页(\s*[/,，]?\s*共\s*\d+\s*页)?|[-—–]\s*\d+\s*[-—–]|\d+\s*/\s*\d+|page\s*\d+(\s*of\s*\d+)?|\d+)$",
    re.IGNORECASE)
#: 目录行："第三章 差旅费 ........ 4"、"3.1 开机前检查……12"
_TOC_LINE = re.compile(r"^.{2,60}?(\.{4,}|…{2,}|·{4,}|\s{2,})\s*\d{1,4}$")
#: 句末标点：行末是这些字符时，下一行一定是新的一句
_SENTENCE_END = "。！？!?；;：:"
#: 新段落 / 新条目的开头：编号、问答、列表符号。以这些开头的行不接到上一行后面
_NEW_ITEM = re.compile(
    r"^(第[一二三四五六七八九十百零\d]+[章节条款编部分]|[一二三四五六七八九十]+[、.]|[(（][一二三四五六七八九十\d]+[)）]"
    r"|\d{1,2}\.\d{1,2}(\.\d{1,2})*\s|\d{1,2}[、．]|[①-⑳]|[-•·*]\s|问[:：]|答[:：]|Q\d*[:：]|A[:：])")
# 注意不把"数字 + 空格"当成新条目：折行后的下一行常以数字开头（"……每晚不超过 / 350 元。"），
# 上一行被排满时它几乎总是续行；"1 范围"这类真正的编号标题，上一行不会是排满的半句话


def clean_layout(text: str, paged: bool = False) -> str:
    """清洗带换页符的文本（或调用方说明是 PDF 的文本）；其余原样返回。页与页之间用空行连接。

    Args:
        text: 抽取出的全文。
        paged: 是否 PDF / 扫描件。只有一页的 PDF 没有换页符，要靠调用方告知，否则折行接不回去。
    """
    if PAGE_BREAK not in text and not paged:
        return text
    pages = [page.split(_NEWLINE) for page in text.split(PAGE_BREAK)]
    repeated = _repeated_edge_lines(pages)
    cleaned: list[tuple[str, tuple[float, int]]] = []
    for lines in pages:
        lines = [line.strip() for line in lines]
        lines = [line for line in lines if line and line not in repeated and not _PAGE_NUMBER.match(line)]
        if not lines or _is_toc_page(lines):
            continue
        full = (max(_width(line) for line in lines), max(len(line) for line in lines))
        cleaned.append((_NEWLINE.join(_join_wrapped(lines, full)), full))
    # 跨页的半句话：上一页最后一行是排满的（不是标题之类的短行）、没有句末标点，下一页第一行不是新条目时接起来
    merged: list[str] = []
    for page, full in cleaned:
        last = merged[-1].rsplit(_NEWLINE, 1)[-1] if merged else ""
        if last and _is_wrapped(last, full) and not _NEW_ITEM.match(page) and not _same_row_prefix(last, page):
            merged[-1] = merged[-1] + _glue(last, page) + page
        else:
            merged.append(page)
    return (_NEWLINE * 2).join(merged)


def _repeated_edge_lines(pages: list[list[str]]) -> set[str]:
    """页眉页脚：出现在多数页面页首或页尾两行内的同一行文字。

    页数少（2~3 页）时要求每一页都有；页数多时一半以上即可（封面、目录页通常没有页眉）。
    行里的数字先抹掉再比，"第 3 页 共 5 页"、"2026-03 版"这类每页数字不同的也能识别。
    """
    if len(pages) < 2:
        return set()
    counter: Counter[str] = Counter()
    originals: dict[str, set[str]] = {}
    for lines in pages:
        stripped = [line.strip() for line in lines if line.strip()]
        for line in set(stripped[:2] + stripped[-2:]):
            key = re.sub(r"\d+", "#", line)
            counter[key] += 1
            originals.setdefault(key, set()).add(line)
    threshold = len(pages) if len(pages) <= 3 else len(pages) // 2 + 1
    return {line for key, count in counter.items() if count >= threshold and len(key) <= 60
            for line in originals[key]}


def _is_toc_page(lines: list[str]) -> bool:
    """目录页：至少 4 行、且一半以上的行是"标题 + 点线 / 空白 + 页码"。"""
    if len(lines) < 4:
        return False
    toc = sum(1 for line in lines if _TOC_LINE.match(line))
    return toc >= 4 and toc * 2 >= len(lines)


def _width(line: str) -> float:
    """行的显示宽度：中文字算 1，英文、数字、半角标点约占半个字宽。按字数判断"排满"会被数字多的行带偏。"""
    return sum(1.0 if ord(ch) > 0x2E7F else 0.55 for ch in line)


def _is_wrapped(line: str, full: tuple[float, int]) -> bool:
    """这一行被排满了（接近本页最宽的行）且没有以句末标点结束：下一行是它的续行。

    "排满"按显示宽度和字数各判断一次，满足其一即可：按版面宽度折行的 PDF 看宽度，
    按固定字数折行的导出工具看字数。
    """
    if not line or line[-1] in _SENTENCE_END:
        return False
    return _width(line) >= full[0] * 0.85 or len(line) >= full[1] * 0.85


def _join_wrapped(lines: list[str], full: tuple[float, int]) -> list[str]:
    """把版面折行接回一行：一行被排满、行末没有句末标点、下一行不是新条目时，下一行是它的续行。"""
    out: list[str] = []
    for line in lines:
        if out:
            previous = out[-1]
            # 接过的行会变长，判断"是否排满"只看它最后一个物理行
            physical = previous.rsplit(_JOIN, 1)[-1]
            if _is_wrapped(physical, full) and not _NEW_ITEM.match(line) and not _same_row_prefix(physical, line):
                out[-1] = previous + _glue(physical, line) + _JOIN + line
                continue
        out.append(line)
    return [line.replace(_JOIN, "") for line in out]


#: 行首的"字母 + 数字"编号：表格里的 P0 / P1、A1 / A2 这类每行一个的代号
_ROW_CODE = re.compile(r"^[A-Za-z]{1,3}\d{1,3}\b")


def _same_row_prefix(previous: str, line: str) -> bool:
    """上一行和这一行都以"字母 + 数字"代号开头（P1 …… / P2 ……）：表格的下一行，不是续行，
    即使上一行排满了（PDF 表格的行常常和正文一样宽）。"""
    return bool(_ROW_CODE.match(previous) and _ROW_CODE.match(line))


def _glue(previous: str, line: str) -> str:
    """接行时中间要不要补空格。

    中文排版按字符折行，英文单词也会被从中间折断（"Age" / "nt"），什么都不能补；
    英文排版在空格处折行，行尾的空格被抽取时去掉了，两个字母之间要补回一个。按上一行以哪种文字为主来判断。
    数字之间永远不补（"预热 2" + "0 分钟" 是"20 分钟"）。
    """
    tail, head = previous[-1], line[:1]
    if not (tail.isascii() and tail.isalpha() and head.isascii() and head.isalpha()):
        return ""
    wide = sum(1 for ch in previous if ord(ch) > 0x2E7F)
    return "" if wide * 3 >= len(previous) else " "
