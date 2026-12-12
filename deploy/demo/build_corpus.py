"""把演示语料里的部分 Markdown 转成真实的 DOCX / PDF / GBK 文本，并生成两份"解析会失败"的 PDF。

为什么要转格式：真实企业的资料大量是 Word 和 PDF，解析链路（python-docx 抽段落 + 表格、pypdf 抽文本层、
GBK 编码回退）都要被真实文件覆盖到，只上传 Markdown 测不出这些分支。

产物写到 deploy/demo/corpus/_built/，随仓库一起提交（演示数据脚本直接使用，用户不需要安装这些依赖）；
修改 Markdown 原稿后重新执行本脚本即可：
  *.docx               段落 + 标题 + 表格
  *.pdf                中文字体嵌入的文本型 PDF（多页）
  *-GBK.txt            Windows 记事本常见的 GBK 编码
  扫描件-*.pdf          只有图片、没有文本层 → 解析失败"文档内容为空"
  加密-*.pdf            设置了打开密码 → 解析失败"PDF 已加密"
  空文件.txt            0 字节 → 上传时直接拒绝

依赖：python-docx、PyMuPDF（pip install python-docx pymupdf）。字体默认用 Windows 的黑体，
其他系统用 --font 指定任意中文 TTF 字体。

用法：python deploy/demo/build_corpus.py [--font /path/to/font.ttf]
"""
from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent / "corpus"
OUT = ROOT / "_built"

# (源 Markdown, 目标格式)
TO_DOCX = [
    "hr/招聘与入职流程.md",
    "finance/采购管理制度.md",
    "legal/合同管理办法.md",
    "admin/固定资产管理办法.md",
    "cs/实施交付手册.md",
    "xinghe/咨询项目管理规范.md",
]
TO_PDF = [
    "product/云帆Insight产品白皮书.md",
    "cs/客户服务等级协议SLA.md",
    "rd/线上故障应急预案.md",
    "legal/个人信息保护制度.md",
]
TO_GBK = [
    "admin/行政办公管理规定.md",
]


def parse_markdown(text: str) -> list[tuple[str, object]]:
    """极简 Markdown 解析：标题、表格、列表项、普通段落。够用于把制度文档转成 Word / PDF。"""
    blocks: list[tuple[str, object]] = []
    lines = text.splitlines()
    i = 0
    while i < len(lines):
        line = lines[i].rstrip()
        if not line.strip() or line.strip().startswith("```"):
            i += 1
            continue
        heading = re.match(r"^(#{1,6})\s+(.*)$", line)
        if heading:
            blocks.append(("heading", (len(heading.group(1)), _plain(heading.group(2)))))
            i += 1
            continue
        if line.lstrip().startswith("|"):
            rows = []
            while i < len(lines) and lines[i].lstrip().startswith("|"):
                cells = [_plain(c.strip()) for c in lines[i].strip().strip("|").split("|")]
                if not all(re.fullmatch(r":?-{3,}:?", c) for c in cells):
                    rows.append(cells)
                i += 1
            blocks.append(("table", rows))
            continue
        bullet = re.match(r"^\s*(?:[-*]|\d+\.)\s+(.*)$", line)
        if bullet:
            blocks.append(("bullet", _plain(bullet.group(1))))
            i += 1
            continue
        blocks.append(("para", _plain(line)))
        i += 1
    return blocks


def _plain(text: str) -> str:
    return re.sub(r"\*\*|__|`", "", text).strip()


def build_docx(src: Path, dest: Path) -> None:
    from docx import Document
    from docx.oxml.ns import qn

    document = Document()
    style = document.styles["Normal"]
    style.font.name = "宋体"
    style.element.rPr.rFonts.set(qn("w:eastAsia"), "宋体")
    for kind, value in parse_markdown(src.read_text(encoding="utf-8")):
        if kind == "heading":
            level, text = value
            document.add_heading(text, level=min(level, 3))
        elif kind == "table":
            rows = value
            table = document.add_table(rows=len(rows), cols=max(len(r) for r in rows))
            table.style = "Table Grid"
            for r, cells in enumerate(rows):
                for c, cell in enumerate(cells):
                    table.cell(r, c).text = cell
        elif kind == "bullet":
            document.add_paragraph(value, style="List Bullet")
        else:
            document.add_paragraph(value)
    document.core_properties.author = "云帆智造"
    document.save(dest)


def _pdf_lines(src: Path) -> list[str]:
    lines: list[str] = []
    for kind, value in parse_markdown(src.read_text(encoding="utf-8")):
        if kind == "heading":
            lines += ["", value[1], ""]
        elif kind == "table":
            lines += ["　".join(row) for row in value]
        elif kind == "bullet":
            lines.append("· " + value)
        else:
            lines.append(value)
    return lines


def build_pdf(src: Path, dest: Path, font: str) -> None:
    """文本型 PDF：逐行排版，自动换页。字体嵌入，pypdf 能抽出中文。"""
    import fitz

    doc = fitz.open()
    width, height, margin, size, leading = 595, 842, 56, 10.5, 17
    chars_per_line = int((width - 2 * margin) / size)
    page, y = None, 0.0
    for raw in _pdf_lines(src):
        wrapped = [raw[k:k + chars_per_line] for k in range(0, max(len(raw), 1), chars_per_line)] or [""]
        for piece in wrapped:
            if page is None or y > height - margin:
                page = doc.new_page(width=width, height=height)
                page.insert_font(fontname="cjk", fontfile=font)
                y = margin
            if piece:
                page.insert_text((margin, y), piece, fontname="cjk", fontsize=size)
            y += leading
    doc.set_metadata({"author": "云帆智造", "title": src.stem})
    # 只嵌入用到的字形：整套中文字体约 9MB，子集化后每份 PDF 只有几十 KB，和真实导出的文件大小相当
    doc.subset_fonts()
    doc.save(dest, garbage=4, deflate=True)


def build_scanned_pdf(src: Path, dest: Path, font: str) -> None:
    """模拟扫描件：先渲染成文本 PDF，再把每页栅格化成图片重新拼成 PDF——没有文本层。"""
    import fitz

    text_pdf = OUT / "_tmp_scan.pdf"
    build_pdf(src, text_pdf, font)
    source = fitz.open(text_pdf)
    scanned = fitz.open()
    for page in source:
        pix = page.get_pixmap(dpi=72, colorspace=fitz.csGRAY)
        out = scanned.new_page(width=page.rect.width, height=page.rect.height)
        out.insert_image(out.rect, pixmap=pix)
    scanned.save(dest)
    source.close()
    text_pdf.unlink()


def build_encrypted_pdf(src: Path, dest: Path, font: str) -> None:
    import fitz

    plain = OUT / "_tmp_enc.pdf"
    build_pdf(src, plain, font)
    doc = fitz.open(plain)
    doc.save(dest, encryption=fitz.PDF_ENCRYPT_AES_256, owner_pw="yunfan-owner", user_pw="yunfan2026")
    doc.close()
    plain.unlink()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--font", default=r"C:\Windows\Fonts\simhei.ttf", help="中文 TTF 字体路径")
    args = parser.parse_args()
    if not Path(args.font).exists():
        print(f"找不到字体 {args.font}，用 --font 指定一个中文 TTF 字体", file=sys.stderr)
        return 1
    OUT.mkdir(exist_ok=True)
    for rel in TO_DOCX:
        src = ROOT / rel
        build_docx(src, OUT / (src.stem + ".docx"))
    for rel in TO_PDF:
        src = ROOT / rel
        build_pdf(src, OUT / (src.stem + ".pdf"), args.font)
    for rel in TO_GBK:
        src = ROOT / rel
        (OUT / (src.stem + "-GBK.txt")).write_bytes(src.read_text(encoding="utf-8").encode("gbk"))
    # 0 字节文件：上传时被拒绝（"文件为空"）
    (OUT / "空文件.txt").write_bytes(b"")
    build_scanned_pdf(ROOT / "it/IT服务指南.md", OUT / "扫描件-设备巡检记录表.pdf", args.font)
    build_encrypted_pdf(ROOT / "finance/2025年度财务预算执行报告.md", OUT / "加密-董事会材料.pdf", args.font)
    for path in sorted(OUT.iterdir()):
        print(f"{path.name:40s} {path.stat().st_size:>8} bytes")
    return 0


if __name__ == "__main__":
    sys.exit(main())
