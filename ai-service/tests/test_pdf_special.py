"""PDF 的特殊情况：扫描页 OCR、加密 PDF（免密 / 需要密码 / 密码不对）、空白文件。都是"文件本身的问题"，
失败时抛 ``PermanentIngestError``，Java 据此直接置为失败而不是空跑自动重试。"""
import io

import pytest
from pypdf import PdfWriter

from app.services.extract import PASSWORD_REQUIRED, PASSWORD_WRONG, PermanentIngestError, extract_text
from app.services.ocr import _to_text


def _blank_pdf(pages: int = 2, user_password: str | None = None, owner_password: str | None = None) -> bytes:
    """只有空白页的 PDF：没有文字层，等同于扫描件。"""
    writer = PdfWriter()
    for _ in range(pages):
        writer.add_blank_page(width=200, height=200)
    if user_password is not None or owner_password is not None:
        writer.encrypt(user_password=user_password or "", owner_password=owner_password, algorithm="AES-256")
    buffer = io.BytesIO()
    writer.write(buffer)
    return buffer.getvalue()


def test_scanned_pages_are_recognized_and_report_progress():
    seen: list[str] = []
    calls: list[tuple[str, float, str]] = []

    def fake_ocr(png: bytes) -> str:
        assert png.startswith(b"\x89PNG")
        seen.append("page")
        return f"第 {len(seen)} 页识别出的巡检记录"

    text = extract_text(_blank_pdf(2), "pdf", ocr=fake_ocr, on_progress=lambda *a: calls.append(a))

    assert "第 1 页识别出的巡检记录" in text and "第 2 页识别出的巡检记录" in text
    assert [c[2] for c in calls] == ["识别扫描页文字 1/2", "识别扫描页文字 2/2", "识别扫描页文字 2/2"]
    assert calls[-1][1] == 1.0


def test_scanned_pdf_without_ocr_says_so():
    with pytest.raises(PermanentIngestError, match="扫描件.*没有启用文字识别"):
        extract_text(_blank_pdf(1), "pdf", ocr=None)


def test_ocr_found_nothing_suggests_clearer_scan():
    with pytest.raises(PermanentIngestError, match="未识别出文字"):
        extract_text(_blank_pdf(1), "pdf", ocr=lambda png: "")


def test_ocr_page_limit():
    seen = []
    extract_text(_blank_pdf(5), "pdf", ocr=lambda png: seen.append(1) or "文字", ocr_max_pages=2)
    assert len(seen) == 2


def test_password_protected_pdf():
    data = _blank_pdf(1, user_password="yunfan2026", owner_password="owner")
    with pytest.raises(PermanentIngestError) as missing:
        extract_text(data, "pdf", ocr=lambda png: "董事会材料")
    assert str(missing.value) == PASSWORD_REQUIRED
    with pytest.raises(PermanentIngestError) as wrong:
        extract_text(data, "pdf", password="nope", ocr=lambda png: "董事会材料")
    assert str(wrong.value) == PASSWORD_WRONG
    # Java 靠"打开密码"四个字判断要不要让用户填写密码
    assert "打开密码" in PASSWORD_REQUIRED and "打开密码" in PASSWORD_WRONG
    # 密码正确：能打开，扫描页也用同一个密码渲染
    assert "董事会材料" in extract_text(data, "pdf", password="yunfan2026", ocr=lambda png: "董事会材料")


def test_owner_password_only_pdf_opens_without_password():
    # 只限制了打印 / 复制：用户密码为空，不需要用户提供密码
    data = _blank_pdf(1, user_password="", owner_password="owner")
    assert "限制打印的文件" in extract_text(data, "pdf", ocr=lambda png: "限制打印的文件")


def test_blank_text_file_is_reported_as_empty():
    with pytest.raises(PermanentIngestError, match="没有内容"):
        extract_text(b" \r\n\t \n", "txt")


def test_ocr_boxes_are_read_line_by_line_left_to_right():
    # 同一行的两个单元格被识别成两个框，顺序打乱；第二行在下面
    result = [
        [[[120, 10], [200, 10], [200, 30], [120, 30]], "30 分钟", 0.98],
        [[[10, 12], [100, 12], [100, 30], [10, 30]], "密码重置", 0.97],
        [[[10, 50], [100, 50], [100, 70], [10, 70]], "软件安装", 0.99],
        [[[10, 90], [100, 90], [100, 110], [10, 110]], "噪点", 0.2],
    ]
    assert _to_text(result) == "密码重置 30 分钟\n软件安装"


# ---------------------------------------------------------------------- 解析流水线


class _FakeJava:
    """原文是需要密码的 PDF；记录上报的进度与结果。"""

    def __init__(self, data: bytes, password_cipher: str):
        self.data, self.password_cipher = data, password_cipher
        self.progress: list[tuple[str, int]] = []
        self.results: list[dict] = []

    async def report_processing(self, document_id):
        pass

    async def download_original(self, document_id):
        return self.data, self.password_cipher

    async def report_progress(self, document_id, stage, percent, detail):
        self.progress.append((stage, percent))

    async def report_ingest(self, document_id, *, status, **kwargs):
        self.results.append({"status": status, **kwargs})


async def _ingest(tmp_path, java):
    from app.core.config import Settings
    from app.schemas.chat import IngestTask
    from app.services.embedder import EmbeddingService
    from app.services.index_store import IndexStore
    from app.services.ingestion import IngestionService

    settings = Settings(_env_file=None, data_dir=tmp_path, internal_token="token-for-test", nacos_enabled=False,
                        ocr_enabled=False)
    settings.ensure_dirs()
    service = IngestionService(settings, EmbeddingService(settings), IndexStore(settings.index_dir), java)
    await service.process(IngestTask(document_id="9", knowledge_base_id="5", owner_id="1",
                                     file_name="董事会材料.pdf", file_type="pdf"))


async def test_missing_password_fails_without_retry(tmp_path):
    java = _FakeJava(_blank_pdf(1, user_password="yunfan2026", owner_password="o"), "")
    await _ingest(tmp_path, java)
    assert java.results == [{"status": "FAILED", "error_message": PASSWORD_REQUIRED, "retryable": False}]
    assert [stage for stage, _ in java.progress] == ["download", "extract"]


async def test_saved_password_is_decrypted_in_memory(tmp_path):
    from app.services.provider import encrypt_secret

    java = _FakeJava(_blank_pdf(1, user_password="yunfan2026", owner_password="o"),
                     encrypt_secret("yunfan2026", "token-for-test"))
    await _ingest(tmp_path, java)
    # 密码对了：能打开，失败原因变成"扫描件没有启用 OCR"（测试里关闭了 OCR），不再是密码问题
    assert java.results[0]["retryable"] is False
    assert "打开密码" not in java.results[0]["error_message"] and "扫描件" in java.results[0]["error_message"]
