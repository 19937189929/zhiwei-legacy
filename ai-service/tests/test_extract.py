"""DOCX 抽取：按原文顺序输出、标题样式转 Markdown 标题、表格转带表头的 Markdown 表格。"""
import io

from docx import Document

from app.services.chunker import split_text
from app.services.extract import extract_text


def _docx(build) -> bytes:
    document = Document()
    build(document)
    buffer = io.BytesIO()
    document.save(buffer)
    return buffer.getvalue()


def _sample(document):
    document.add_heading("项目实施交付手册", level=0)
    document.add_heading("一、交付阶段", level=2)
    table = document.add_table(rows=3, cols=3)
    for r, row in enumerate([["阶段", "交付物", "周期"], ["启动", "项目章程", "第 1 周"], ["验收", "验收报告 | 签字页", "第 8 周"]]):
        for c, value in enumerate(row):
            table.cell(r, c).text = value
    document.add_paragraph("标准项目交付周期为 8 周。")
    document.add_heading("二、现场安全", level=2)
    document.add_paragraph("进入厂区须佩戴安全帽。")


def test_docx_keeps_original_order_and_headings():
    text = extract_text(_docx(_sample), "docx")

    lines = text.split("\n")
    assert lines[0] == "# 项目实施交付手册"
    assert "## 一、交付阶段" in lines and "## 二、现场安全" in lines
    # 表格留在所属章节里，不再被挪到文末
    assert text.index("## 一、交付阶段") < text.index("| 阶段 |") < text.index("标准项目") < text.index("## 二、现场安全")


def test_docx_table_becomes_markdown_table_with_header():
    text = extract_text(_docx(_sample), "docx")

    assert "| 阶段 | 交付物 | 周期 |\n| --- | --- | --- |\n| 启动 | 项目章程 | 第 1 周 |" in text
    # 单元格里的竖线被转义，不会多出一列
    assert r"| 验收 | 验收报告 \| 签字页 | 第 8 周 |" in text


def test_docx_merged_cells_are_not_repeated():
    def build(document):
        table = document.add_table(rows=2, cols=3)
        table.cell(0, 0).merge(table.cell(0, 1)).text = "合并表头"
        table.cell(0, 2).text = "说明"
        for c, value in enumerate(["甲", "乙", "丙"]):
            table.cell(1, c).text = value

    text = extract_text(_docx(build), "docx")

    # 合并单元格只出现一次，被跨过的列留空，"说明"仍然对齐第 3 列
    assert text.split("\n")[0] == "| 合并表头 | | 说明 |"
    assert "| 甲 | 乙 | 丙 |" in text


def test_long_docx_table_split_repeats_header():
    def build(document):
        document.add_heading("职级薪资", level=1)
        table = document.add_table(rows=41, cols=3)
        for c, value in enumerate(["职级", "下限", "上限"]):
            table.cell(0, c).text = value
        for r in range(1, 41):
            for c, value in enumerate([f"P{r}", f"{r * 1000} 元/月", f"{r * 1500} 元/月"]):
                table.cell(r, c).text = value

    chunks = split_text(extract_text(_docx(build), "docx"), 300, 50)

    assert len(chunks) > 1
    assert all("| 职级 | 下限 | 上限 |\n| --- | --- | --- |" in c for c in chunks)


def test_docx_nested_table_content_is_kept():
    """单元格里嵌套的表格内容不能丢（python-docx 的 cell.text 不包含嵌套表格）。"""

    def build(document):
        table = document.add_table(rows=2, cols=2)
        table.cell(0, 0).text = "报价"
        table.cell(0, 1).text = "金额"
        table.cell(1, 0).text = "明细"
        inner = table.cell(1, 1).add_table(rows=2, cols=2)
        for r, row in enumerate([["硬件", "1 万"], ["服务", "2 千"]]):
            for c, value in enumerate(row):
                inner.cell(r, c).text = value

    text = extract_text(_docx(build), "docx")

    # NFKC 会把全角的"；"折成半角";"
    assert "硬件 / 1 万;服务 / 2 千" in text
    assert text.split("\n")[2] == "| 明细 | 硬件 / 1 万;服务 / 2 千 |"
