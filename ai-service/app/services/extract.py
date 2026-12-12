"""文本抽取。

只处理 Java 侧白名单中的四种格式。解析失败要给出可读原因，
前端会把 errorMessage 展示在文档卡片上。

PDF 的三种特殊情况：
- **扫描件**（页面只有图片、没有文字层）：这些页用 pdfium 渲染成图片后做 OCR（``ocr.py``），和文字层混排的 PDF
  只识别缺文字的那几页；
- **只限制了打印 / 复制的加密 PDF**（只有所有者密码）：不需要密码就能打开，直接解析；
- **设置了打开密码的 PDF**：需要用户在"重新解析"时提供密码；没有提供或密码不对时给出明确提示，
  Java 据 ``PermanentIngestError`` 直接置为失败，不再空跑自动重试。

链路位置：解析流水线第一步，输入是从 Java 下载的原始字节，输出是清洗后的纯文本。
函数均为同步阻塞实现，由调用方放到线程池执行。
"""
from __future__ import annotations

import io
import logging
import re
from pathlib import Path
from typing import Callable

from app.utils.text import normalize_text

logger = logging.getLogger(__name__)

#: 进度回调：(阶段, 0~1 的阶段内进度, 说明)。在线程池里调用，实现方负责切回事件循环。
ProgressCallback = Callable[[str, float, str], None]
#: 识别一张 PNG 图片、返回文字；为 None 表示不做 OCR。
OcrFunc = Callable[[bytes], str]

#: 失败原因里的"打开密码"四个字被 Java（``KbDocument.needsPassword``）用来判断要不要让用户填写密码，改措辞时两边一起改。
PASSWORD_REQUIRED = "PDF 设置了打开密码，请在“重新解析”时填写密码"
PASSWORD_WRONG = "PDF 打开密码不正确，请重新填写"
#: PDF 页与页之间的分隔：换页符单独占一行（旧切法把它当成段落边界）
PAGE_SEPARATOR = "\n\f\n"


class PermanentIngestError(ValueError):
    """文件本身的问题：没有文字、需要密码、密码不对、格式损坏。重试多少次结果都一样，Java 收到后直接置为失败。"""


def extract_text(data: bytes, file_type: str, file_name: str = "", *, password: str | None = None,
                 ocr: OcrFunc | None = None, ocr_max_pages: int = 100, ocr_scale: float = 2.5,
                 ocr_min_chars: int = 10, on_progress: ProgressCallback | None = None) -> str:
    """按文件类型抽取纯文本。

    Args:
        data: 文件原始字节。
        file_type: Java 记录的类型（``kb_document.file_type``），优先使用；为空时取文件名后缀。
        file_name: 原始文件名，仅作类型兜底。
        password: PDF 的打开密码（明文，只在内存里）；没有设置时为 None。
        ocr: 识别图片的函数；为 None 时扫描页不做识别。
        ocr_max_pages: 一篇文档最多识别的页数，防止几百页的扫描件占满 CPU。
        ocr_scale: 渲染倍数（相对 72 DPI）。
        ocr_min_chars: 文字层少于这么多字的页视为扫描页。
        on_progress: 进度回调，见 ``ProgressCallback``。

    Raises:
        PermanentIngestError: 文件本身的问题，消息会作为 ``errorMessage`` 回传 Java。
    """
    suffix = (file_type or Path(file_name).suffix.lstrip(".") or "").lower()
    if suffix == "pdf":
        return _extract_pdf(data, password, ocr, ocr_max_pages, ocr_scale, ocr_min_chars, on_progress)
    if suffix == "docx":
        return _extract_docx(data)
    if suffix in {"md", "markdown", "txt"}:
        return _extract_plain(data)
    raise PermanentIngestError(f"不支持的文件类型: {suffix or 'unknown'}")


def _extract_pdf(data: bytes, password: str | None, ocr: OcrFunc | None, ocr_max_pages: int, ocr_scale: float,
                 ocr_min_chars: int, on_progress: ProgressCallback | None) -> str:
    """逐页抽取文字层；文字层几乎为空的页（扫描页）渲染成图片做 OCR。页间以空行分隔。"""
    from pypdf import PdfReader

    try:
        reader = PdfReader(io.BytesIO(data))
    except Exception as exc:  # noqa: BLE001
        raise PermanentIngestError(f"PDF 无法读取，文件可能已损坏：{exc}") from exc

    if reader.is_encrypted:
        # 先试空密码：只设了所有者密码（限制打印 / 复制）的 PDF 用空密码就能打开
        if not reader.decrypt(""):
            if not password:
                raise PermanentIngestError(PASSWORD_REQUIRED)
            if not reader.decrypt(password):
                raise PermanentIngestError(PASSWORD_WRONG)

    texts: list[str] = []
    scanned: list[int] = []
    for index, page in enumerate(reader.pages):
        try:
            text = page.extract_text() or ""
        except Exception as exc:  # noqa: BLE001
            # 单页损坏只跳过该页，不让整篇失败
            logger.warning("extract pdf page %s failed: %s", index, exc)
            text = ""
        texts.append(text)
        if len(text.strip()) < ocr_min_chars:
            scanned.append(index)

    if scanned and ocr is not None:
        _ocr_pages(data, password, texts, scanned[:ocr_max_pages], ocr, ocr_scale, on_progress)
        if len(scanned) > ocr_max_pages:
            logger.warning("pdf has %s scanned pages, only the first %s recognized", len(scanned), ocr_max_pages)

    # 页与页之间用换页符分隔：版面清洗（layout.py）据此识别页眉页脚、目录页和跨页断句
    text = normalize_text(PAGE_SEPARATOR.join(t for t in texts if t.strip()))
    if not text.strip():
        if scanned and ocr is None:
            raise PermanentIngestError("未提取到文字：这是扫描件（页面只有图片），当前没有启用文字识别（OCR）")
        if scanned:
            raise PermanentIngestError("未识别出文字：扫描件可能太模糊、倾斜或是空白页，请换一份更清晰的扫描件")
        raise PermanentIngestError("PDF 中没有文字内容")
    return text


def _ocr_pages(data: bytes, password: str | None, texts: list[str], pages: list[int], ocr: OcrFunc,
               scale: float, on_progress: ProgressCallback | None) -> None:
    """用 pdfium 渲染需要识别的页并 OCR，结果写回 ``texts`` 对应位置。单页失败只跳过该页。"""
    import pypdfium2 as pdfium

    from app.services.ocr import render_page_png

    document = pdfium.PdfDocument(data, password=password or None)
    try:
        for done, index in enumerate(pages, start=1):
            if on_progress is not None:
                on_progress("ocr", (done - 1) / len(pages), f"识别扫描页文字 {done}/{len(pages)}")
            try:
                recognized = ocr(render_page_png(document[index], scale))
            except Exception as exc:  # noqa: BLE001
                logger.warning("ocr pdf page %s failed: %s", index, exc)
                continue
            if recognized.strip():
                texts[index] = recognized
        if on_progress is not None:
            on_progress("ocr", 1.0, f"识别扫描页文字 {len(pages)}/{len(pages)}")
    finally:
        document.close()


def _extract_docx(data: bytes) -> str:
    """按原文顺序抽取段落与表格，输出切块器认得的 Markdown 结构。

    - 段落和表格按正文里的先后顺序输出（``document.paragraphs`` / ``document.tables`` 是分开的两个列表，
      直接用会把所有表格挪到文末，表格就和它所在的章节分开了）；
    - Word 的"标题 1/2/3"样式转成 ``#`` 标题，切块器才能做到"标题不和正文分开"；
    - 表格转成 Markdown 表格（第一行是表头，后面带分隔行），切块器拆长表时每一片都会重复表头。
    """
    from docx import Document
    from docx.oxml.ns import qn
    from docx.table import Table
    from docx.text.paragraph import Paragraph

    try:
        document = Document(io.BytesIO(data))
    except Exception as exc:  # noqa: BLE001
        raise PermanentIngestError(f"DOCX 无法读取，文件可能已损坏或设置了打开密码：{exc}") from exc

    blocks: list[str] = []
    for child in document.element.body.iterchildren():
        if child.tag == qn("w:p"):
            paragraph = Paragraph(child, document)
            text = paragraph.text.strip()
            if text:
                blocks.append(_docx_heading_prefix(paragraph) + text)
        elif child.tag == qn("w:tbl"):
            table = _docx_table(Table(child, document))
            if table:
                blocks.append(table)
    return normalize_text("\n\n".join(blocks))


_DOCX_HEADING_STYLE = re.compile(r"^(?:heading|标题)\s*(\d)$", re.IGNORECASE)


def _docx_heading_prefix(paragraph) -> str:
    """Word 标题样式对应的 Markdown 前缀：标题 N -> N 个 ``#``；文档标题（Title）当一级标题；正文为空串。"""
    name = (paragraph.style.name if paragraph.style is not None else "") or ""
    if name.strip().lower() == "title":
        return "# "
    match = _DOCX_HEADING_STYLE.match(name.strip())
    return "#" * min(int(match.group(1)), 6) + " " if match else ""


def _cell_text(cell) -> str:
    """单元格里的纯文本。单元格内嵌套的表格按行展开成 "a / b"，用"；"拼接——``cell.text`` 只返回段落，
    嵌套表格里的内容会整段丢掉（合并报价单、多级清单里很常见）。"""
    from docx.oxml.ns import qn
    from docx.table import Table
    from docx.text.paragraph import Paragraph

    parts: list[str] = []
    for child in cell._tc.iterchildren():
        if child.tag == qn("w:p"):
            text = Paragraph(child, cell).text.strip()
            if text:
                parts.append(text)
        elif child.tag == qn("w:tbl"):
            for row in Table(child, cell).rows:
                cells: list[str] = []
                previous = None
                for nested in row.cells:
                    if nested._tc is previous:
                        continue
                    previous = nested._tc
                    cells.append(_cell_text(nested))
                if any(cells):
                    parts.append(" / ".join(value for value in cells if value))
    return "；".join(parts)


def _docx_table(table) -> str:
    """Word 表格 -> Markdown 表格。第一行当表头；空单元格保留占位，列才对得上。"""
    rows: list[list[str]] = []
    for row in table.rows:
        cells: list[str] = []
        previous = None
        for cell in row.cells:
            # 横向合并的单元格 python-docx 会按跨的列数重复返回同一个单元格：内容只写在第一列，
            # 被跨过的列留空占位，后面的列才不会错位
            if cell._tc is previous:
                cells.append("")
                continue
            previous = cell._tc
            # 单元格内的换行压成空格（一行表格只能占一行），竖线转义，避免被当成列分隔
            cells.append(" ".join(_cell_text(cell).split()).replace("|", "\\|"))
        if any(cells):
            rows.append(cells)
    if not rows:
        return ""
    width = max(len(row) for row in rows)
    lines = ["| " + " | ".join(row + [""] * (width - len(row))) + " |" for row in rows]
    lines.insert(1, "| " + " | ".join(["---"] * width) + " |")
    return "\n".join(lines)


def _extract_plain(data: bytes) -> str:
    """按 utf-8 -> gb18030 -> latin-1 依次尝试解码纯文本。只有空白字符的文件直接报"没有内容"。"""
    if not data.strip():
        raise PermanentIngestError("文件没有内容（只有空白字符）")
    # gb18030 覆盖 GBK/GB2312，兼容 Windows 记事本保存的中文文件；
    # latin-1 能解码任意字节，实际上是最后一道兜底，下面的 replace 分支基本不会走到
    for encoding in ("utf-8", "gb18030", "latin-1"):
        try:
            return normalize_text(data.decode(encoding))
        except UnicodeDecodeError:
            continue
    return normalize_text(data.decode("utf-8", errors="replace"))
