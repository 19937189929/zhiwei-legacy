from app.services.chunker import split_text


def test_split_keeps_sentences_and_size():
    """多段落文本按句子边界切块：块数大于 1、无空块、每块不超过 size，关键句未丢失。"""
    text = (
        "差旅报销需要提交出差申请单、交通票据、住宿发票和费用明细。"
        "住宿标准按城市级别执行，一线城市每晚不超过六百元。"
        "超过标准的部分由个人承担，特殊情况需要部门负责人审批。"
        "\n\n"
        "报销流程：员工提交申请，直属主管审批，财务复核票据后打款。"
        "每月二十五日统一处理上月报销，逾期顺延到下月。"
    ) * 6

    chunks = split_text(text, size=300, overlap=50)

    assert len(chunks) > 1
    assert all(chunk.strip() for chunk in chunks)
    assert all(len(chunk) <= 300 for chunk in chunks)
    assert any("住宿标准" in chunk for chunk in chunks)
    assert any("每月二十五日" in chunk for chunk in chunks)


def test_empty_text_returns_no_chunks():
    """纯空白文本返回空列表。"""
    assert split_text("   \n\n  ") == []


def test_long_sentence_without_punctuation_is_split():
    """无标点超长句走硬切：不死循环、每块不超过 size，且覆盖全部原文。"""
    text = "甲" * 1200
    chunks = split_text(text, size=300, overlap=60)
    assert len(chunks) >= 4
    assert all(len(chunk) <= 300 for chunk in chunks)
    assert sum(len(chunk) for chunk in chunks) >= 1200


# ------------------------------------------------------------------ 结构感知：标题、重叠、表格

import re

_HEADING = re.compile(r"^#{1,6}\s")


def _manual(sections: int = 6, sentences: int = 6) -> str:
    """模拟制度文档：每章一个标题 + 若干句正文。"""
    parts = []
    for n in range(1, sections + 1):
        body = "".join(f"第{n}章第{k}条规定员工应当遵守相应的管理制度并按要求办理手续。" for k in range(1, sentences + 1))
        parts.append(f"## 第{n}章 规定{n}\n\n{body}")
    return "\n\n".join(parts)


def test_heading_never_ends_a_chunk():
    """标题行挂到它下面的正文前面，不会单独落在上一片的末尾。"""
    chunks = split_text(_manual(), size=300, overlap=60)
    assert len(chunks) > 3
    for chunk in chunks[:-1]:
        assert not _HEADING.match(chunk.split("\n")[-1]), chunk
    # 每一章的标题都和本章第一句在同一片里
    for n in range(1, 7):
        assert any(f"## 第{n}章" in c and f"第{n}章第1条" in c for c in chunks)


def test_overlap_starts_at_sentence_boundary():
    """重叠按整句带入：非首片如果以重叠开头，开头一定是某句话的开头，而不是半句。"""
    text = "".join(f"第{k}条：员工报销须在费用发生后三十日内提交，逾期不予受理。" for k in range(1, 40))
    chunks = split_text(text, size=300, overlap=80)
    assert len(chunks) > 2
    for chunk in chunks[1:]:
        assert re.match(r"^第\d+条", chunk), chunk[:30]
    # 确实有重叠：相邻两片共享至少一整句
    assert any(c1.split("。")[-2] in c2 for c1, c2 in zip(chunks, chunks[1:]))


def test_no_overlap_across_sections():
    """新片从新章节开始时不带上一章的句子。"""
    chunks = split_text(_manual(), size=300, overlap=80)
    for chunk in chunks:
        if "## " in chunk:
            assert chunk.startswith("## "), chunk[:40]


def test_long_table_repeats_header():
    """超长表格按行拆，续表每一片都带表头行和分隔行；表格行一行不丢。"""
    header = "| 职级 | 下限 | 中位 | 上限 |\n| --- | --- | --- | --- |"
    rows = [f"| P{n} | {n * 1000:,} | {n * 1300:,} | {n * 1600:,} |" for n in range(1, 60)]
    text = "## 薪酬带宽\n\n" + header + "\n" + "\n".join(rows)
    chunks = split_text(text, size=300, overlap=60)
    assert len(chunks) > 2
    assert chunks[0].startswith("## 薪酬带宽")
    for chunk in chunks:
        assert "| 职级 | 下限 | 中位 | 上限 |" in chunk and "| --- |" in chunk, chunk[:60]
        assert len(chunk) <= 300
    for row in rows:
        assert sum(row in c for c in chunks) == 1, row


def test_short_table_kept_whole_with_its_heading():
    """不超长的表格整张保留，并且和它的标题在同一片。"""
    text = "## 住宿标准\n\n| 城市 | 标准 |\n| --- | --- |\n| 一线城市 | 600 元 |\n| 其他城市 | 350 元 |"
    assert split_text(text) == [text.replace("\n\n", "\n")]


def test_all_lines_preserved():
    """切片不丢内容：原文每一行都出现在某一片里。"""
    text = _manual(8, 9)
    joined = "\n".join(split_text(text, size=250, overlap=60))
    for line in text.split("\n"):
        if line.strip():
            assert line.strip() in joined or all(s in joined for s in line.split("。") if s), line[:30]


def test_table_after_text_keeps_section_title():
    """表格前面隔着一段说明时，表格所在的切片也带章节标题；同一片里标题只出现一次。"""
    intro = "住宿费按城市级别实行上限管理，超出部分由个人承担，确有需要的须事前审批。" * 4
    table = "| 城市级别 | 每晚上限 |\n| --- | --- |\n" + "\n".join(f"| 城市{n} | {n * 100} 元 |" for n in range(1, 12))
    text = f"## 四、住宿标准\n\n{intro}\n\n{table}\n\n## 五、交通\n\n高铁二等座据实报销。"
    chunks = split_text(text, size=300, overlap=60)
    for chunk in chunks:
        if "| 城市" in chunk:
            assert "## 四、住宿标准" in chunk, chunk[:60]
        assert chunk.count("## 四、住宿标准") <= 1
