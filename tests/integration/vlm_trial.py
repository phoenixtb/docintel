#!/usr/bin/env python3
"""
VLM trial: how well a vision model reads the hard pages on its own, page by page.

Renders every page of the PDF hard pages (`hard_pages.py`, or a private manifest) at the DPI
ingestion-service sends to its VLM, asks the model at an OpenAI-compatible endpoint (LMForge by
default) to read each page, and scores each document's text with its parse checks, the evidence
spans of its questions, and the numbers the model wrote that are not in that document (its text
layer and `image_text`, the text its images hold): misread or invented. A document's pages are
joined before scoring, so `near` and `order` see one text where the pipeline sees chunks.
Sampling is what ingestion-service sends (`--sampling production`: the model's built-in profile
in docintel_common's model_profile_resolver, else temperature 0.1) unless `--sampling greedy`. Time per page is the client's view, model load included on the first page.
Compare first runs: LMForge's MLX engine caches work for an image it has seen, so a repeat run
of the same pages reports a fraction of the time (Qwen2.5-VL 3B: 9 s a page cold, 2 s repeated).

Every page is read, not only those the router escalates, so a model's reading is compared on
tables, columns, charts and scans alike. The retrieval check, not this, decides whether a model
is adopted (ADR-0019).

    cd tests/integration && uv run --frozen python vlm_trial.py --model qwen2.5-vl:3b:4bit
        [--prompt docintel|ocr|text|docling] [--sampling production|greedy]
        [--url http://localhost:11430/v1]
        [--private-hard-pages manifest.json] [--out reports/vlm-trial.json]

Exit code 0 when every page was answered, 1 otherwise.
"""

from __future__ import annotations

import argparse
import base64
import io
import json
import re
import statistics
import sys
import time
from collections.abc import Callable, Sequence
from pathlib import Path

import httpx
import pypdfium2

import hard_pages
from evidence import Check, Chunk, run_check

DPI = 150  # ingestion-service's VLM_RENDER_DPI default

PROMPTS = {
    # ingestion-service's prompt (src/extractors/vlm.py _EXTRACTION_PROMPT; test_vlm_trial.py
    # keeps them equal).
    "docintel": (
        "You are a document digitization assistant. "
        "Extract ALL text from this page exactly as it appears, preserving structure. "
        "For tables: output each row on its own line with cells separated by ' | '. "
        "For equations: use LaTeX notation inline, e.g. $E = mc^2$. "
        "Output ONLY the extracted content — no preamble, no commentary."
    ),
    "ocr": "OCR:",  # PaddleOCR-VL
    "text": "Text Recognition:",  # GLM-OCR
    "docling": "Convert this page to docling.",  # Granite Docling (DocTags)
}

# ingestion-service's sampling: lib/docintel-common model_profile_resolver.BUILTIN_PROFILES by model
# family (test_vlm_trial.py keeps them equal), else src/extractors/vlm.py's defaults.
PRODUCTION_SAMPLING = {
    "qwen2.5-vl": {"temperature": 0.1, "top_p": 0.9, "max_tokens": 4096, "frequency_penalty": 0.3,
                   "presence_penalty": 0.0, "repetition_penalty": 1.15},
}
DEFAULT_SAMPLING = {"temperature": 0.1, "max_tokens": 4096}


def sampling_for(model: str, kind: str, max_tokens: int) -> dict:
    if kind == "greedy":
        return {"temperature": 0.0, "max_tokens": max_tokens}
    family = next((f for f in PRODUCTION_SAMPLING if f in model), None)
    return {**(PRODUCTION_SAMPLING[family] if family else DEFAULT_SAMPLING), "max_tokens": max_tokens}


NUMBER = re.compile(r"\d+(?:[.,]\d+)*")

Ask = Callable[[bytes], tuple[str, float, int]]


def render_pages(pdf: bytes, dpi: int = DPI) -> list[bytes]:
    """One PNG per page."""
    document = pypdfium2.PdfDocument(pdf)
    try:
        images = []
        for page in document:
            buffer = io.BytesIO()
            page.render(scale=dpi / 72).to_pil().save(buffer, format="PNG")
            images.append(buffer.getvalue())
        return images
    finally:
        document.close()


def text_layer(pdf: bytes) -> str:
    document = pypdfium2.PdfDocument(pdf)
    try:
        return "\n".join(page.get_textpage().get_text_range() for page in document)
    finally:
        document.close()


def plain(text: str) -> str:
    """DocTags and other markup as text: location tokens dropped, every other tag a space."""
    text = re.sub(r"<loc_\d+>", "", text)
    text = re.sub(r"<(?:nl|/?otsl|/?doctag)>", "\n", text)
    return re.sub(r"<[^>]+>", " ", text)


def numbers(text: str) -> set[str]:
    found = set(NUMBER.findall(text))
    return found | {n.replace(",", "") for n in found}


def invented_numbers(text: str, known: set[str]) -> list[str]:
    """Numbers in `text` not in `known`, the document's own: a misread or an invention."""
    return [n for n in NUMBER.findall(text) if n not in known and n.replace(",", "") not in known]


def document_numbers(document: hard_pages.Document) -> set[str] | None:
    """The document's own numbers; None when nothing says what its images hold."""
    layer = text_layer(document.content)
    if not layer.strip() and not document.image_text:
        return None
    return numbers(layer + "\n" + document.image_text)


def score(document: hard_pages.Document, page_texts: Sequence[str]) -> dict:
    text = "\n".join(plain(t) for t in page_texts)
    known = document_numbers(document)
    whole = [Chunk("0", document.filename, document.filename, 0, None, "trial", text)]
    failed = [check.describe() for check in document.checks if not run_check(check, whole)]
    spans = [span for question in document.questions for span in question.evidence]
    missing = [span for span in spans if not run_check(Check("present", span), whole)]
    return {
        "checks": len(document.checks), "checks_failed": failed,
        "evidence": len(spans), "evidence_missing": missing,
        "invented_numbers": invented_numbers(text, known) if known is not None else None,
    }


def lmforge_ask(client: httpx.Client, url: str, model: str, prompt: str, sampling: dict) -> Ask:
    endpoint = f"{url.rstrip('/')}/chat/completions"

    def ask(png: bytes) -> tuple[str, float, int]:
        image = "data:image/png;base64," + base64.b64encode(png).decode()
        body = {
            "model": model, **sampling,
            "messages": [{"role": "user", "content": [
                {"type": "text", "text": prompt},
                {"type": "image_url", "image_url": {"url": image}},
            ]}],
        }
        start = time.monotonic()
        response = client.post(endpoint, json=body)
        seconds = time.monotonic() - start
        response.raise_for_status()
        data = response.json()
        tokens = (data.get("usage") or {}).get("completion_tokens") or 0
        return data["choices"][0]["message"]["content"] or "", seconds, tokens

    return ask


class TrialStopped(Exception):
    """A page got no usable answer; `report` holds the pages read before it."""

    def __init__(self, reason: str, report: dict) -> None:
        super().__init__(reason)
        self.report = report


def run(documents: Sequence[hard_pages.Document], ask: Ask, max_tokens: int,
        log: Callable[[str], None] = print) -> dict:
    results: list[dict] = []
    seconds: list[float] = []
    tokens: list[int] = []

    def report() -> dict:
        return {"documents": results, "summary": summarise(results, seconds, tokens, max_tokens)}

    for document in documents:
        texts = []
        for index, png in enumerate(render_pages(document.content), start=1):
            try:
                text, secs, count = ask(png)
            except (httpx.HTTPError, KeyError, IndexError, TypeError, ValueError) as exc:
                detail = exc.response.text[:300] if isinstance(exc, httpx.HTTPStatusError) else repr(exc)
                raise TrialStopped(f"{document.filename} p{index}: {detail}", report()) from exc
            texts.append(text)
            seconds.append(secs)
            tokens.append(count)
            log(f"{document.filename} p{index}: {secs:.1f} s, {count} tokens")
        results.append({"document": document.filename, "pages": texts, **score(document, texts)})
    return report()


def summarise(results: list[dict], seconds: list[float], tokens: list[int], max_tokens: int) -> dict:
    return {
        "pages": len(seconds),
        "checks_passed": sum(r["checks"] - len(r["checks_failed"]) for r in results),
        "checks": sum(r["checks"] for r in results),
        "evidence_found": sum(r["evidence"] - len(r["evidence_missing"]) for r in results),
        "evidence": sum(r["evidence"] for r in results),
        "invented_numbers": sum(len(r["invented_numbers"] or []) for r in results),
        "documents_without_number_check": [r["document"] for r in results if r["invented_numbers"] is None],
        "median_s": round(statistics.median(seconds), 1) if seconds else None,
        "max_s": round(max(seconds), 1) if seconds else None,
        "total_s": round(sum(seconds), 1),
        "pages_at_max_tokens": sum(1 for t in tokens if t >= max_tokens),
        "tokens": tokens,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--model", required=True)
    parser.add_argument("--prompt", choices=sorted(PROMPTS), default="docintel")
    parser.add_argument("--sampling", choices=("production", "greedy"), default="production")
    parser.add_argument("--url", default="http://localhost:11430/v1")
    parser.add_argument("--max-tokens", type=int, default=4096)  # ingestion-service's default
    parser.add_argument("--timeout", type=float, default=600.0)
    parser.add_argument("--private-hard-pages", type=Path)
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()

    pool = hard_pages.load_private(args.private_hard_pages) if args.private_hard_pages else hard_pages.documents()
    documents = [d for d in pool if d.filename.lower().endswith(".pdf")]
    sampling = sampling_for(args.model, args.sampling, args.max_tokens)
    meta = {"model": args.model, "prompt": args.prompt, "sampling": sampling, "url": args.url, "dpi": DPI}
    status = 0
    with httpx.Client(timeout=args.timeout) as client:
        try:
            report = run(documents, lmforge_ask(client, args.url, args.model, PROMPTS[args.prompt], sampling),
                         args.max_tokens)
        except TrialStopped as stopped:
            print(f"The model gave no usable answer: {stopped}", file=sys.stderr)
            report, status = stopped.report, 1
    report.update(meta)
    for result in report["documents"]:
        for failure in result["checks_failed"]:
            print(f"   check failed  {result['document']}: {failure}")
        for number in result["invented_numbers"] or []:
            print(f"   not in source {result['document']}: {number}")
    print(json.dumps({k: v for k, v in report["summary"].items() if k != "tokens"}))
    if args.out:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(json.dumps(report, indent=1))
    return status


if __name__ == "__main__":
    sys.exit(main())
