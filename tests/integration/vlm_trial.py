#!/usr/bin/env python3
"""
VLM trial: how well a vision model reads the hard pages on its own, page by page.

Renders every page of the PDF hard pages (`hard_pages.py`, or a private manifest) at the DPI
ingestion-service sends to its VLM, asks the model at an OpenAI-compatible endpoint (LMForge by
default) to read each page, and scores each document's text with its parse checks, the evidence
spans of its questions, and the numbers the model wrote that appear nowhere in the source (read,
not invented). Time per page is the client's view, model load included on the first page.
Compare first runs: LMForge's MLX engine caches work for an image it has seen, so a repeat run
of the same pages reports a fraction of the time (Qwen2.5-VL 3B: 9 s a page cold, 2 s repeated).

Every page is read, not only those the router escalates, so a model's reading is compared on
tables, columns, charts and scans alike. The retrieval check, not this, decides whether a model
is adopted (ADR-0019).

    cd tests/integration && uv run --frozen python vlm_trial.py --model qwen2.5-vl:3b:4bit
        [--prompt docintel|ocr|text|docling] [--url http://localhost:11430/v1]
        [--private-hard-pages manifest.json] [--out reports/vlm-trial.json]

Exit code 0 when every page was answered, 1 otherwise.
"""

from __future__ import annotations

import argparse
import base64
import io
import json
import re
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
    """Numbers in `text` found in no source: a misread or an invention."""
    return [n for n in NUMBER.findall(text) if n not in known and n.replace(",", "") not in known]


def score(document: hard_pages.Document, page_texts: Sequence[str], known: set[str]) -> dict:
    text = "\n".join(plain(t) for t in page_texts)
    whole = [Chunk("0", document.filename, document.filename, 0, None, "trial", text)]
    failed = [check.describe() for check in document.checks if not run_check(check, whole)]
    spans = [span for question in document.questions for span in question.evidence]
    missing = [span for span in spans if not run_check(Check("present", span), whole)]
    return {
        "checks": len(document.checks), "checks_failed": failed,
        "evidence": len(spans), "evidence_missing": missing,
        "invented_numbers": invented_numbers(text, known),
    }


def lmforge_ask(url: str, model: str, prompt: str, max_tokens: int, timeout: float) -> Ask:
    endpoint = f"{url.rstrip('/')}/chat/completions"

    def ask(png: bytes) -> tuple[str, float, int]:
        image = "data:image/png;base64," + base64.b64encode(png).decode()
        body = {
            "model": model, "temperature": 0.0, "max_tokens": max_tokens,
            "messages": [{"role": "user", "content": [
                {"type": "text", "text": prompt},
                {"type": "image_url", "image_url": {"url": image}},
            ]}],
        }
        start = time.monotonic()
        response = httpx.post(endpoint, json=body, timeout=timeout)
        seconds = time.monotonic() - start
        response.raise_for_status()
        data = response.json()
        tokens = (data.get("usage") or {}).get("completion_tokens") or 0
        return data["choices"][0]["message"]["content"] or "", seconds, tokens

    return ask


def run(documents: Sequence[hard_pages.Document], ask: Ask, known: set[str],
        log: Callable[[str], None] = print) -> dict:
    results, seconds, tokens = [], [], []
    for document in documents:
        texts = []
        for index, png in enumerate(render_pages(document.content), start=1):
            text, secs, count = ask(png)
            texts.append(text)
            seconds.append(secs)
            tokens.append(count)
            log(f"{document.filename} p{index}: {secs:.1f} s, {count} tokens")
        results.append({"document": document.filename, "pages": texts, **score(document, texts, known)})
    ordered = sorted(seconds)
    return {
        "documents": results,
        "summary": {
            "pages": len(seconds),
            "checks_passed": sum(r["checks"] - len(r["checks_failed"]) for r in results),
            "checks": sum(r["checks"] for r in results),
            "evidence_found": sum(r["evidence"] - len(r["evidence_missing"]) for r in results),
            "evidence": sum(r["evidence"] for r in results),
            "invented_numbers": sum(len(r["invented_numbers"]) for r in results),
            "median_s": round(ordered[len(ordered) // 2], 1) if ordered else None,
            "max_s": round(ordered[-1], 1) if ordered else None,
            "total_s": round(sum(seconds), 1),
            "max_tokens_hit": None,  # filled by main, which knows the cap
            "tokens": tokens,
        },
    }


def known_numbers(documents: Sequence[hard_pages.Document], builtin: bool) -> set[str]:
    """Numbers of the sources: text layers, and for the built-in pages the module that drew the scans."""
    known: set[str] = set()
    for document in documents:
        known |= numbers(text_layer(document.content))
    if builtin:
        known |= numbers(Path(hard_pages.__file__).read_text())
    return known


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--model", required=True)
    parser.add_argument("--prompt", choices=sorted(PROMPTS), default="docintel")
    parser.add_argument("--url", default="http://localhost:11430/v1")
    parser.add_argument("--max-tokens", type=int, default=4096)  # ingestion-service's default
    parser.add_argument("--timeout", type=float, default=600.0)
    parser.add_argument("--private-hard-pages", type=Path)
    parser.add_argument("--out", type=Path)
    args = parser.parse_args()

    builtin = args.private_hard_pages is None
    pool = hard_pages.documents() if builtin else hard_pages.load_private(args.private_hard_pages)
    documents = [d for d in pool if d.filename.lower().endswith(".pdf")]
    ask = lmforge_ask(args.url, args.model, PROMPTS[args.prompt], args.max_tokens, args.timeout)
    try:
        report = run(documents, ask, known_numbers(documents, builtin))
    except httpx.HTTPError as exc:
        detail = exc.response.text[:300] if isinstance(exc, httpx.HTTPStatusError) else str(exc)
        print(f"The model did not answer: {detail}", file=sys.stderr)
        return 1
    summary = report["summary"]
    summary["max_tokens_hit"] = sum(1 for t in summary["tokens"] if t >= args.max_tokens)
    report.update(model=args.model, prompt=args.prompt, url=args.url, dpi=DPI)
    for result in report["documents"]:
        for failure in result["checks_failed"]:
            print(f"   check failed  {result['document']}: {failure}")
        for number in result["invented_numbers"]:
            print(f"   not in source {result['document']}: {number}")
    print(json.dumps({k: v for k, v in summary.items() if k != "tokens"}))
    if args.out:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(json.dumps(report, indent=1))
    return 0


if __name__ == "__main__":
    sys.exit(main())
