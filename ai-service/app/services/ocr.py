"""扫描件文字识别（OCR）。

链路位置：``extract.py`` 抽取 PDF 时，文字层几乎为空的页（扫描件、拍照转的 PDF）先用 pdfium 渲染成图片，
再交给这里识别；识别出的文字和正常文字层一样进入切分、向量化、全文索引。

引擎是 RapidOCR（PaddleOCR 的 PP-OCR 中英文模型转 ONNX，CPU 推理，模型随安装包自带）：完全离线、
不依赖企业是否接入了大模型，中文识别质量远好于 Tesseract。引擎第一次用时才加载（约 1 秒），之后常驻内存。

依赖在 ``requirements-ocr.txt`` 里单独声明：镜像里一定安装；本机开发环境装不上（例如 Python 版本太新、没有
onnxruntime 的安装包）时 ``available()`` 返回 False，扫描件按原来的方式提示"未提取到文字"，其他功能不受影响。
"""
from __future__ import annotations

import io
import logging
import threading
from typing import Protocol

logger = logging.getLogger(__name__)


class OcrEngine(Protocol):
    """识别一张图片，返回按阅读顺序排好的文字（行之间换行）。"""

    def __call__(self, image_png: bytes) -> str: ...


_lock = threading.Lock()
_engine = None
_load_error: str | None = None


def available() -> bool:
    """OCR 引擎能否使用（第一次调用时尝试加载）。"""
    return _load() is not None


def unavailable_reason() -> str:
    return _load_error or ""


def recognize(image_png: bytes) -> str:
    """识别一张 PNG 图片。引擎不可用时返回空串。线程安全：解析在线程池里并发执行。"""
    engine = _load()
    if engine is None:
        return ""
    # onnxruntime 的会话本身可以并发调用；这里不加锁，几篇扫描件同时解析时可以并行识别
    result, _ = engine(image_png)
    return _to_text(result or [])


def _load():
    global _engine, _load_error
    if _engine is not None or _load_error is not None:
        return _engine
    with _lock:
        if _engine is None and _load_error is None:
            try:
                from rapidocr_onnxruntime import RapidOCR

                _engine = RapidOCR()
                logger.info("ocr engine loaded (rapidocr-onnxruntime)")
            except Exception as exc:  # noqa: BLE001 - 没装依赖、模型损坏都只影响扫描件
                _load_error = f"{exc.__class__.__name__}: {exc}"
                logger.warning("ocr engine unavailable, scanned pages will not be recognized: %s", _load_error)
    return _engine


def _to_text(result: list) -> str:
    """把识别框整理成阅读顺序：按纵向位置分行（中心点落在同一行高度范围内算一行），行内从左到右。

    RapidOCR 返回 ``[[四个角点], 文字, 置信度], ...``，顺序大致是从上到下但不保证同一行内的先后；
    表格一行里的几个单元格会被识别成几个框，按横坐标排好、用空格隔开，切块后仍能看出是同一行。
    """
    boxes = []
    for item in result:
        try:
            points, text, score = item[0], str(item[1]).strip(), float(item[2])
        except (IndexError, TypeError, ValueError):
            continue
        if not text or score < 0.5:
            continue
        ys = [p[1] for p in points]
        xs = [p[0] for p in points]
        boxes.append((min(ys), max(ys), min(xs), text))
    if not boxes:
        return ""
    boxes.sort(key=lambda b: (b[0], b[2]))
    lines: list[list[tuple]] = []
    for box in boxes:
        top, bottom = box[0], box[1]
        center = (top + bottom) / 2
        if lines:
            last = lines[-1]
            last_top = min(b[0] for b in last)
            last_bottom = max(b[1] for b in last)
            if last_top <= center <= last_bottom:
                last.append(box)
                continue
        lines.append([box])
    return "\n".join(" ".join(b[3] for b in sorted(line, key=lambda b: b[2])) for line in lines)


def render_page_png(page, scale: float) -> bytes:
    """把 pdfium 的一页渲染成 PNG。scale 是相对 72 DPI 的倍数（2.5 ≈ 180 DPI）。"""
    image = page.render(scale=scale, grayscale=True).to_pil()
    buffer = io.BytesIO()
    image.save(buffer, format="PNG")
    return buffer.getvalue()
