"""
Tests for extractor modules.

- digital / layout: require pypdfium2 / docling — skipped if not available
- tesseract: skipped if pytesseract / tesseract binary not present
- vlm: mocks httpx — always runs
"""

from __future__ import annotations

import asyncio
import unittest.mock as mock
from pathlib import Path

import pytest


# ── digital ──────────────────────────────────────────────────────────────────

class TestDigitalExtractor:
    def test_returns_string(self, tmp_path):
        pytest.importorskip("pypdfium2")
        from src.extractors.digital import extract_digital

        # A non-existent path should return "" without raising
        result = extract_digital(tmp_path / "missing.pdf", page_index=0)
        assert isinstance(result, str)

    def test_out_of_range_page(self, tmp_path):
        pytest.importorskip("pypdfium2")
        from src.extractors.digital import extract_digital

        # pypdfium2 raises on open for non-PDF; function should catch and return ""
        fake = tmp_path / "fake.pdf"
        fake.write_bytes(b"not a pdf")
        result = extract_digital(fake, page_index=999)
        assert result == ""


# ── tesseract ─────────────────────────────────────────────────────────────────

class TestTesseractExtractor:
    def test_missing_file_returns_empty_and_neg_conf(self, tmp_path):
        pytest.importorskip("pytesseract")
        pytest.importorskip("pypdfium2")
        from src.extractors.ocr_tesseract import extract_tesseract

        text, conf, wv, noise = extract_tesseract(tmp_path / "missing.pdf", page_index=0)
        assert text == ""
        assert conf == -1.0
        assert wv == -1.0
        assert noise == 0

    def test_invalid_pdf_returns_empty_and_neg_conf(self, tmp_path):
        pytest.importorskip("pytesseract")
        pytest.importorskip("pypdfium2")
        from src.extractors.ocr_tesseract import extract_tesseract

        fake = tmp_path / "fake.pdf"
        fake.write_bytes(b"not a pdf")
        text, conf, wv, noise = extract_tesseract(fake, page_index=0)
        assert text == ""
        assert conf == -1.0
        assert wv == -1.0
        assert noise == 0


# ── vlm (mocked) ──────────────────────────────────────────────────────────────

class TestVlmExtractor:
    def _make_semaphore(self):
        return asyncio.Semaphore(1)

    @pytest.mark.asyncio
    async def test_success_path(self, tmp_path):
        from src.extractors.vlm import extract_vlm

        fake_pdf = tmp_path / "test.pdf"
        fake_pdf.write_bytes(b"dummy")

        mock_response = mock.MagicMock()
        mock_response.status_code = 200
        mock_response.json.return_value = {
            "choices": [{"message": {"content": "Extracted text"}}]
        }
        mock_response.raise_for_status = mock.MagicMock()

        with mock.patch("src.extractors.vlm._render_page_png", return_value=b"fakepng"):
            with mock.patch("httpx.AsyncClient") as mock_client_cls:
                mock_client = mock.AsyncMock()
                mock_client.post = mock.AsyncMock(return_value=mock_response)
                mock_client_cls.return_value.__aenter__ = mock.AsyncMock(return_value=mock_client)
                mock_client_cls.return_value.__aexit__ = mock.AsyncMock(return_value=False)

                result = await extract_vlm(
                    path=fake_pdf,
                    page_index=0,
                    vlm_url="http://localhost:11430/v1",
                    vlm_model="qwen2.5-vl:3b:4bit",
                    semaphore=self._make_semaphore(),
                )

        assert result == "Extracted text"

    @pytest.mark.asyncio
    async def test_render_failure_returns_empty(self, tmp_path):
        from src.extractors.vlm import extract_vlm

        fake_pdf = tmp_path / "test.pdf"
        fake_pdf.write_bytes(b"dummy")

        with mock.patch("src.extractors.vlm._render_page_png", return_value=None):
            result = await extract_vlm(
                path=fake_pdf,
                page_index=0,
                vlm_url="http://localhost:11430/v1",
                vlm_model="qwen2.5-vl:3b:4bit",
                semaphore=self._make_semaphore(),
                max_retries=1,
            )

        assert result == ""

    @pytest.mark.asyncio
    async def test_503_triggers_retry(self, tmp_path):
        from src.extractors.vlm import extract_vlm

        fake_pdf = tmp_path / "test.pdf"
        fake_pdf.write_bytes(b"dummy")

        resp_503 = mock.MagicMock()
        resp_503.status_code = 503
        resp_503.headers = {"Retry-After": "0"}

        resp_200 = mock.MagicMock()
        resp_200.status_code = 200
        resp_200.json.return_value = {"choices": [{"message": {"content": "recovered"}}]}
        resp_200.raise_for_status = mock.MagicMock()

        with mock.patch("src.extractors.vlm._render_page_png", return_value=b"fakepng"):
            with mock.patch("httpx.AsyncClient") as mock_client_cls:
                mock_client = mock.AsyncMock()
                mock_client.post = mock.AsyncMock(side_effect=[resp_503, resp_200])
                mock_client_cls.return_value.__aenter__ = mock.AsyncMock(return_value=mock_client)
                mock_client_cls.return_value.__aexit__ = mock.AsyncMock(return_value=False)

                result = await extract_vlm(
                    path=fake_pdf,
                    page_index=0,
                    vlm_url="http://localhost:11430/v1",
                    vlm_model="qwen2.5-vl:3b:4bit",
                    semaphore=self._make_semaphore(),
                    max_retries=3,
                )

        assert result == "recovered"


# --- the pipeline keeps what it has read -------------------------------------------------

from src.extractors.vlm import LoadBudget  # noqa: E402


def _vlm_client(responses):
    """httpx.AsyncClient patched to answer each POST with the next response."""
    patcher = mock.patch("httpx.AsyncClient")
    client_cls = patcher.start()
    client = mock.AsyncMock()
    client.post = mock.AsyncMock(side_effect=responses)
    client_cls.return_value.__aenter__ = mock.AsyncMock(return_value=client)
    client_cls.return_value.__aexit__ = mock.AsyncMock(return_value=False)
    return patcher, client


def _response(status, content="", retry_after=None):
    resp = mock.MagicMock()
    resp.status_code = status
    resp.headers = {"Retry-After": retry_after} if retry_after is not None else {}
    resp.json.return_value = {"choices": [{"message": {"content": content}}]}
    resp.raise_for_status = mock.MagicMock()
    return resp


class FakeSleep:
    """The sleep extract_vlm is given: records each wait, nothing waits."""

    def __init__(self, semaphore):
        self.slept, self.semaphore, self.held_while_sleeping = [], semaphore, False

    async def __call__(self, seconds):
        self.held_while_sleeping |= self.semaphore.locked()
        self.slept.append(seconds)


async def _extract(tmp_path, responses, **kwargs):
    from src.extractors.vlm import extract_vlm

    semaphore = asyncio.Semaphore(1)
    fake = FakeSleep(semaphore)
    patcher, client = _vlm_client(responses)
    try:
        with mock.patch("src.extractors.vlm._render_page_png", return_value=b"fakepng"):
            text = await extract_vlm(
                path=tmp_path / "scan.pdf", page_index=0, vlm_url="http://lmforge/v1", vlm_model="vlm",
                semaphore=semaphore, sleep=fake, **kwargs,
            )
    finally:
        patcher.stop()
    return text, fake, client


@pytest.mark.asyncio
async def test_a_loading_model_is_waited_for_without_spending_an_error_retry(tmp_path):
    loading = [_response(503, retry_after="20") for _ in range(6)]
    text, fake, client = await _extract(tmp_path, [*loading, _response(200, "Grader MP-7 | 4938")],
                                        max_retries=1, load_budget=LoadBudget(180))

    assert text == "Grader MP-7 | 4938"
    assert fake.slept == [20.0] * 6
    assert client.post.await_count == 7
    assert not fake.held_while_sleeping


@pytest.mark.asyncio
async def test_a_model_still_loading_after_the_budget_gives_no_text(tmp_path):
    text, fake, client = await _extract(tmp_path, [_response(503, retry_after="25") for _ in range(10)],
                                        load_budget=LoadBudget(60))
    assert text == ""
    assert fake.slept == [25.0, 25.0, 10.0]  # the last wait is what the budget had left, then one more ask
    assert client.post.await_count == 4


@pytest.mark.asyncio
async def test_the_load_budget_is_shared_by_a_documents_pages(tmp_path):
    budget = LoadBudget(30)
    first, fake, _ = await _extract(tmp_path, [_response(503, retry_after="20") for _ in range(5)], load_budget=budget)
    second, fake_second, client = await _extract(tmp_path, [_response(503, retry_after="20")], load_budget=budget)

    assert (first, second) == ("", "")
    assert fake.slept == [20.0, 10.0]
    assert fake_second.slept == []  # the next page asks once and moves on
    assert client.post.await_count == 1


@pytest.mark.asyncio
async def test_a_zero_retry_after_still_waits_a_second(tmp_path):
    text, fake, _ = await _extract(tmp_path, [_response(503, retry_after="0"), _response(200, "read")],
                                   load_budget=LoadBudget(180))
    assert text == "read"
    assert fake.slept == [1.0]


@pytest.mark.asyncio
async def test_loading_waits_do_not_spend_the_error_retries(tmp_path):
    import httpx

    responses = [_response(503, retry_after="5"), httpx.ReadTimeout("slow"), _response(503, retry_after="5"),
                 httpx.ReadTimeout("slow"), _response(200, "read")]
    text, fake, _ = await _extract(tmp_path, responses, max_retries=3, load_budget=LoadBudget(180))
    assert text == "read"
    assert fake.slept == [5.0, 1, 5.0, 2]


@pytest.mark.asyncio
async def test_error_retries_back_off_outside_the_semaphore(tmp_path):
    import httpx

    timeouts = [httpx.ReadTimeout("slow"), httpx.ReadTimeout("slow")]
    text, fake, _ = await _extract(tmp_path, [*timeouts, _response(200, "read")], max_retries=3)
    assert text == "read"
    assert fake.slept == [1, 2]
    assert not fake.held_while_sleeping


@pytest.mark.parametrize("header, seconds", [(None, 5.0), ("12", 12.0), ("Wed, 21 Oct 2026 07:28:00 GMT", 5.0),
                                             ("0", 1.0), ("-3", 1.0)])
def test_retry_after_is_read_as_seconds_and_anything_else_waits_the_default(header, seconds):
    from src.extractors.vlm import _retry_after

    assert _retry_after(header) == seconds


def test_an_escalated_page_keeps_the_tesseract_text_when_the_vlm_gives_none():
    from src.pipeline import escalated_page_text

    assert escalated_page_text("| Grader MP-7 | 4938 |", "Grader MP-7 4938", 1) == ("| Grader MP-7 | 4938 |", "vlm")
    assert escalated_page_text("", "Grader MP-7 4938", 1) == ("Grader MP-7 4938", "tesseract_fallback")
    assert escalated_page_text("  \n", "", 1) == ("", "tesseract_fallback")


def test_layout_text_includes_what_docling_files_under_a_picture():
    from docling_core.types.doc import DocItemLabel, DoclingDocument

    from src.extractors.layout import _page_text

    doc = DoclingDocument(name="page")
    doc.add_text(label=DocItemLabel.SECTION_HEADER, text="Kestrel Works production report")
    picture = doc.add_picture()
    doc.add_text(label=DocItemLabel.TEXT, text="Tomrel pump 2967 3248 6283 3592", parent=picture)

    assert "Tomrel pump 2967 3248 6283 3592" not in doc.export_to_text()  # what was lost
    assert "Tomrel pump 2967 3248 6283 3592" in _page_text(doc)
