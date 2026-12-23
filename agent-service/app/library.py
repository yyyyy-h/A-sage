"""Local extraction and page rendering for files owned by a learner."""

import base64
import io
import os
import shutil
import subprocess
import tempfile
import zipfile
from contextlib import closing
from pathlib import Path
from threading import Lock

MAX_BYTES = 25 * 1024 * 1024
MAX_PAGES = 400
PAGE_CHARS = 12000
_pdf_lock = Lock()
_office_types = {
    "application/msword": (".doc", None),
    "application/vnd.ms-powerpoint": (".ppt", None),
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document": (".docx", "word/document.xml"),
    "application/vnd.openxmlformats-officedocument.presentationml.presentation": (".pptx", "ppt/presentation.xml"),
}


def _image(data: bytes):
    from PIL import Image, ImageOps

    try:
        with Image.open(io.BytesIO(data), formats=["PNG", "JPEG", "GIF", "WEBP"]) as original:
            if original.width * original.height > 32_000_000:
                raise ValueError("Image dimensions exceed limit")
            return ImageOps.exif_transpose(original).convert("RGB")
    except (OSError, Image.DecompressionBombError) as error:
        raise ValueError("Invalid image") from error


def _png(image) -> bytes:
    image.thumbnail((1800, 1800))
    buffer = io.BytesIO()
    image.save(buffer, format="PNG")
    return buffer.getvalue()


def _ocr(image) -> str:
    if not shutil.which("tesseract"):
        return ""
    try:
        result = subprocess.run(["tesseract", "stdin", "stdout", "-l", os.getenv("LIBRARY_OCR_LANGS", "eng+chi_sim")],
                                input=_png(image), capture_output=True, check=True, timeout=4)
        return result.stdout.decode("utf-8", errors="replace").strip()
    except (subprocess.SubprocessError, OSError):
        return ""


def _validate_office(data: bytes, marker: str | None):
    if marker:
        try:
            with zipfile.ZipFile(io.BytesIO(data)) as archive:
                if (marker not in archive.namelist() or len(archive.infolist()) > 8000
                        or sum(item.file_size for item in archive.infolist()) > 160 * 1024 * 1024):
                    raise ValueError("Invalid Office package")
        except zipfile.BadZipFile as error:
            raise ValueError("Invalid Office package") from error
    elif not data.startswith(bytes.fromhex("D0CF11E0A1B11AE1")):
        raise ValueError("Invalid Office document")


_excel_types = {
    "application/vnd.ms-excel": None,
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet": "xl/workbook.xml",
}


def _excel_pages(data: bytes, mime: str) -> list[str]:
    from python_calamine import CalamineError, SheetTypeEnum, SheetVisibleEnum, load_workbook

    _validate_office(data, _excel_types[mime])
    pages = []
    try:
        with load_workbook(io.BytesIO(data)) as book:
            for index, meta in enumerate(book.sheets_metadata):
                if meta.visible != SheetVisibleEnum.Visible or meta.typ != SheetTypeEnum.WorkSheet:
                    continue
                sheet = book.get_sheet_by_index(index)
                if sheet.start is None:
                    continue
                if sheet.width * (sheet.end[0] + 1) > 2_000_000:
                    raise ValueError("Oversized worksheet")
                header = f"工作表：{meta.name}（起始列 {sheet.start[1] + 1}）\n"
                page = header
                for number, row in enumerate(sheet.iter_rows(), 1):
                    cells = "\t".join(" ".join(str(value).split()) for value in row).rstrip()
                    if not cells:
                        continue
                    line = f"{number}\t{cells}\n"
                    # Keep rows together within the chief chat's 2400-character page window.
                    while line:
                        if len(page) + len(line) > 2400 and page != header:
                            pages.append(page)
                            page = header
                        if len(pages) >= MAX_PAGES or len(header) >= 2400:
                            raise ValueError("Workbook page limit exceeded")
                        room = 2400 - len(page)
                        page += line[:room]
                        line = line[room:]
                if page != header:
                    pages.append(page)
    except CalamineError as error:
        raise ValueError("Cannot read workbook") from error
    if not pages:
        raise ValueError("No visible worksheet data")
    return pages


def _office_to_pdf(data: bytes, mime: str) -> bytes:
    extension, marker = _office_types[mime]
    _validate_office(data, marker)
    with tempfile.TemporaryDirectory(prefix="sage-library-") as directory:
        root = Path(directory)
        original = root / ("source" + extension)
        original.write_bytes(data)
        try:
            subprocess.run(["soffice", f"-env:UserInstallation={(root / 'profile').as_uri()}",
                            "--headless", "--convert-to", "pdf", "--outdir", str(root), str(original)],
                           timeout=50, capture_output=True, check=True)
        except subprocess.SubprocessError as error:
            raise ValueError("Office conversion failed") from error
        pdf = root / "source.pdf"
        if not pdf.is_file() or pdf.stat().st_size > MAX_BYTES:
            raise ValueError("Missing or oversized rendered document")
        return pdf.read_bytes()


def _pdf_pages(data: bytes) -> tuple[list[str], str | None]:
    import pypdfium2 as pdfium

    pages = []
    needs_ocr = []
    with _pdf_lock:
        try:
            with pdfium.PdfDocument(data) as document:
                if not 1 <= len(document) <= MAX_PAGES:
                    raise ValueError("PDF page limit exceeded")
                for index in range(len(document)):
                    with closing(document[index]) as page:
                        with closing(page.get_textpage()) as text_page:
                            text = text_page.get_text_bounded().strip()
                        pages.append(text)
                        if len(text) < 32:
                            needs_ocr.append(index)
        except pdfium.PdfiumError as error:
            raise ValueError("PDF could not be opened") from error
    for index in needs_ocr[:20]:
        pages[index] = _ocr(_render_pdf(data, index)) or pages[index]
    warning = "部分页面文字无法提取，可在对话中让 Agent 查看页面图像" if any(not pages[i] for i in needs_ocr) else None
    return pages, warning


def _render_pdf(data: bytes, index: int):
    import pypdfium2 as pdfium

    with _pdf_lock:
        try:
            with pdfium.PdfDocument(data) as document:
                if not 0 <= index < len(document):
                    raise ValueError("Page does not exist")
                with closing(document[index]) as page:
                    scale = min(2, 1800 / max(page.get_size()))
                    with closing(page.render(scale=scale)) as bitmap:
                        return bitmap.to_pil().convert("RGB")
        except pdfium.PdfiumError as error:
            raise ValueError("PDF page could not be rendered") from error


def parse_file(data: bytes, mime: str) -> dict:
    if not 0 < len(data) <= MAX_BYTES:
        raise ValueError("Invalid file size")
    preview = None
    warning = None
    if mime == "text/plain":
        encoding = "utf-16" if data.startswith((b"\xff\xfe", b"\xfe\xff")) else "utf-8-sig"
        try:
            text = data.decode(encoding)
        except UnicodeError:
            text = data.decode("gb18030")
        if "\0" in text or not text.strip() or len(text) > MAX_PAGES * 5000:
            raise ValueError("Invalid or oversized text")
        pages = [text[i:i + 5000] for i in range(0, len(text), 5000)]
    elif mime in _excel_types:
        pages = _excel_pages(data, mime)
    elif mime.startswith("image/"):
        pages = [_ocr(_image(data))]
        warning = "图片可发给模型查看，未提取到可搜索的文字" if not pages[0] else None
    elif mime == "application/pdf" or mime in _office_types:
        if mime in _office_types:
            preview = _office_to_pdf(data, mime)
        pages, warning = _pdf_pages(preview or data)
    else:
        raise ValueError("Unsupported input")
    if any(len(page) > PAGE_CHARS for page in pages):
        warning = "部分页面只索引前 12000 字，可下载原文件查看全文"
    return {"pages": [page.replace("\0", "")[:PAGE_CHARS] for page in pages],
            "previewPdf": base64.b64encode(preview).decode("ascii") if preview else None, "warning": warning}


def page_image(data: bytes, mime: str, page: int) -> str:
    image = _render_pdf(data, page - 1) if mime == "application/pdf" else _image(data)
    image.thumbnail((1800, 1800))
    buffer = io.BytesIO()
    image.save(buffer, format="JPEG", quality=86)
    return "data:image/jpeg;base64," + base64.b64encode(buffer.getvalue()).decode("ascii")
