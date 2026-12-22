"""vlm_trial.py: rendering, scoring, the request it sends, and what it shares with ingestion-service."""

import ast
import json
from pathlib import Path

import httpx
import pytest

import hard_pages
import vlm_trial

REPO = Path(__file__).parents[2]
INGESTION_VLM = REPO / "services/ingestion-service/src/extractors/vlm.py"
RESOLVER = REPO / "lib/docintel-common/docintel_common/model_profile_resolver.py"


def _assigned(path: Path, name: str) -> ast.expr:
    for node in ast.parse(path.read_text()).body:
        targets = node.targets if isinstance(node, ast.Assign) else [node.target] if isinstance(node, ast.AnnAssign) else []
        if any(getattr(t, "id", "") == name for t in targets):
            return node.value
    raise AssertionError(f"{name} not found in {path}")


def test_the_docintel_prompt_is_the_one_ingestion_service_sends():
    assert vlm_trial.PROMPTS["docintel"] == ast.literal_eval(_assigned(INGESTION_VLM, "_EXTRACTION_PROMPT"))


def test_production_sampling_is_the_resolvers_built_in_profile():
    profiles = _assigned(RESOLVER, "BUILTIN_PROFILES")
    for key, call in zip(profiles.keys, profiles.values, strict=True):
        family = ast.literal_eval(key)
        if family in vlm_trial.PRODUCTION_SAMPLING:
            given = {kw.arg: ast.literal_eval(kw.value) for kw in call.keywords}
            assert vlm_trial.PRODUCTION_SAMPLING[family] == given
    assert "qwen2.5-vl" in vlm_trial.PRODUCTION_SAMPLING


def test_a_model_without_a_profile_gets_ingestions_default_temperature():
    assert vlm_trial.sampling_for("mlx-community/PaddleOCR-VL-1.8-8bit", "production", 4096) == \
        {"temperature": 0.1, "max_tokens": 4096}
    assert vlm_trial.sampling_for("qwen2.5-vl:3b:4bit", "greedy", 2048) == {"temperature": 0.0, "max_tokens": 2048}
    assert vlm_trial.sampling_for("qwen2.5-vl:3b:4bit", "production", 4096)["repetition_penalty"] == 1.15


def test_every_page_of_a_pdf_is_rendered():
    pages = vlm_trial.render_pages(hard_pages.table_multipage().content)
    assert len(pages) == 2
    assert all(page.startswith(b"\x89PNG") for page in pages)


def test_doctags_are_read_as_text():
    doctags = "<doctag><otsl><loc_12><fcel>Grader MP-7<fcel>4938<nl></otsl></doctag>"
    assert vlm_trial.plain(doctags).split() == ["Grader", "MP-7", "4938"]


def _reader(rows, tokens=40):
    """A model that reads the table's rows back."""
    text = "\n".join(" | ".join(row) for row in rows)
    return lambda png: (text, 1.5, tokens)


def _run(documents, ask, max_tokens=4096):
    return vlm_trial.run(documents, ask, max_tokens, log=lambda _: None)


def test_a_model_that_reads_every_row_passes_every_check_and_invents_nothing():
    report = _run([hard_pages.table_simple()], _reader(hard_pages.OUTPUT_ROWS))

    result = report["documents"][0]
    assert result["checks_failed"] == []
    assert result["evidence_missing"] == []
    assert result["invented_numbers"] == []
    assert report["summary"]["pages"] == 1
    assert report["summary"]["median_s"] == 1.5


def test_a_misread_number_fails_its_check_and_is_counted_as_not_in_the_source():
    rows = [("Tomrel pump", "2967", "3248", "6833", "3592") if r[0] == "Tomrel pump" else r
            for r in hard_pages.OUTPUT_ROWS]
    result = _run([hard_pages.table_simple()], _reader(rows))["documents"][0]

    assert any("Tomrel pump" in failure for failure in result["checks_failed"])
    assert result["invented_numbers"] == ["6833"]


def test_a_number_of_another_hard_page_is_still_not_in_this_documents_source():
    chart = hard_pages.chart()
    swapped = [(site, "6283" if site == "Hask" else value) for site, value in hard_pages.CHART]  # 6283: table_simple
    result = _run([chart], _reader(swapped))["documents"][0]
    assert result["invented_numbers"] == ["6283"]


def test_the_values_a_chart_shows_only_in_its_image_count_as_its_source():
    result = _run([hard_pages.chart()], _reader(hard_pages.CHART))["documents"][0]
    assert result["invented_numbers"] == []
    assert result["checks_failed"] == []


def test_a_scan_with_nothing_said_about_its_images_is_not_number_checked():
    scan = hard_pages.scan_table()
    unknown = hard_pages.Document(scan.filename, scan.file_type, scan.element, scan.content, scan.checks,
                                  scan.questions)
    report = _run([unknown], _reader([("Grader MP-7", "4938")]))
    assert report["documents"][0]["invented_numbers"] is None
    assert report["summary"]["documents_without_number_check"] == ["hard-scan-table.pdf"]


def test_a_documents_pages_are_joined_before_its_checks_run():
    document = hard_pages.table_multipage()
    answers = iter(["... | KX-4473", "86.45 | ..."])  # the row's two cells either side of the break
    result = _run([document], lambda png: (next(answers), 1.0, 10))["documents"][0]
    assert not any("KX-4473" in failure for failure in result["checks_failed"])


def test_pages_that_reach_the_token_cap_are_counted():
    report = _run([hard_pages.table_simple()], _reader(hard_pages.OUTPUT_ROWS, tokens=2048), max_tokens=2048)
    assert report["summary"]["pages_at_max_tokens"] == 1


def test_numbers_written_with_a_thousands_comma_match_the_source_without_it():
    assert vlm_trial.invented_numbers("4,938 litres", {"4938"}) == []


def test_the_request_carries_the_model_the_prompt_the_page_and_the_sampling():
    seen = {}

    def answer(request: httpx.Request) -> httpx.Response:
        seen.update(url=str(request.url), body=json.loads(request.content))
        return httpx.Response(200, json={"choices": [{"message": {"content": "read"}}],
                                         "usage": {"completion_tokens": 3}})

    client = httpx.Client(transport=httpx.MockTransport(answer))
    sampling = vlm_trial.sampling_for("qwen2.5-vl:3b:4bit", "production", 4096)
    ask = vlm_trial.lmforge_ask(client, "http://lmforge/v1/", "qwen2.5-vl:3b:4bit", "OCR:", sampling)

    text, _, tokens = ask(b"\x89PNGpage")

    assert (text, tokens) == ("read", 3)
    assert seen["url"] == "http://lmforge/v1/chat/completions"
    body = seen["body"]
    assert body["model"] == "qwen2.5-vl:3b:4bit"
    assert body["repetition_penalty"] == 1.15 and body["temperature"] == 0.1
    content = body["messages"][0]["content"]
    assert content[0] == {"type": "text", "text": "OCR:"}
    assert content[1]["image_url"]["url"].startswith("data:image/png;base64,")


def test_a_malformed_answer_stops_the_trial_and_keeps_the_pages_already_read():
    answers = iter([("| Brask valve | 4825 |", 1.0, 5)])

    def ask(png):
        try:
            return next(answers)
        except StopIteration:
            raise KeyError("choices") from None

    with pytest.raises(vlm_trial.TrialStopped) as stopped:
        _run([hard_pages.table_simple(), hard_pages.chart()], ask)

    assert "hard-chart.pdf p1" in str(stopped.value)
    assert [r["document"] for r in stopped.value.report["documents"]] == ["hard-table-simple.pdf"]
