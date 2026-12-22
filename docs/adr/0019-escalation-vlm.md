# ADR-0019 — The escalation VLM stays Qwen2.5-VL 3B

Status: accepted; in code (no model change). Measured on an Apple M3 Pro (36 GB) only.

## Context

ingestion-service reads a PDF page by page. A page Tesseract reads badly goes to a vision model on
LMForge (`LLM_VLM_MODEL`, default `qwen2.5-vl:3b:4bit`), and the page keeps its Tesseract text if
that model gives none. Market research (2026-12-22) found that document-specialist models of about
1B parameters lead the public benchmarks (OmniDocBench v1.6). It proposed a head-to-head of
PaddleOCR-VL-1.8 and Granite Docling V2 500M against the incumbent, with GLM-OCR in reserve. Those
benchmarks are self-reported, saturated and GPU-measured, so the decision rests on this
repository's hard pages and retrieval check.

Before the trial, the incumbent itself had never run on the measuring machine:
`scripts/setup-lmforge.sh` did not pull it. Until it was pulled for this trial, every baseline
was measured without a VLM.

## Method

- `tests/integration/vlm_trial.py`: the 14 pages of the PDF hard pages, rendered at 150 DPI, are
  each read by the model alone, at temperature 0 with at most 4,096 tokens. Each document's text
  is scored with its parse checks, the evidence spans of its questions, and the numbers written
  that appear in no source.
- Every page is read, not only those the router escalates, so tables, columns, a chart, a form
  and scans are all compared. Each model gets the prompt it was trained for: ingestion's own
  prompt, `OCR:`, `Text Recognition:` or `Convert this page to docling.`
- Times and peak memory come from mlx-vlm 0.8.1 (the library LMForge's MLX engine runs), in a
  fresh process. A repeat run through LMForge reuses its cache for images already seen and reports
  a fraction of the time. LMForge cannot serve Granite Docling and GLM-OCR at all (below), so
  those two ran only this way.
- Then the retrieval check (`run_tests.py --retrieval-only --compare-baseline`) ran with the
  incumbent present.

## Results

| Model (MLX) | Parse checks | Evidence spans | Numbers not in source | Median s/page | Slowest page | Peak memory |
|---|---|---|---|---|---|---|
| Qwen2.5-VL 3B, 4-bit (incumbent) | 29/34 | 24/24 | 0 | 9.0 | 75 s (repetition to 4,096 tokens) | 4.2 GB |
| GLM-OCR, 8-bit | 30/34 | 21/24 | 0 | 6.4 | 55 s | 2.8 GB |
| PaddleOCR-VL-1.8, 8-bit | 26/34 | 20/24 | 0 | 2.4 | 22 s | 2.0 GB |
| Granite Docling V2 500M | 12/34 | 11/24 | 0 | 0.9 | 8 s | 2.0 GB |

- **Qwen2.5-VL** is the only model that reads the chart's values from the image. It fails reading
  order on the two-column page, keeps the running header and footer, and looped on the densest
  page.
- **GLM-OCR** drops the running header and footer, but misses the chart values.
- **PaddleOCR-VL** misses the chart values, one merged-header cell, and the header and footer
  removal.
- **Granite Docling V2** answered plain text that ends after a page's title and caption, never
  DocTags and never the table. Through LMForge it is refused as "not a vision model": LMForge's
  model-type list knows neither `granite_docling` nor `glm_ocr`.
- Every model fails the sentence cut by a page break, because it reads one page at a time.

With the incumbent present, the retrieval check held the baseline with the same figures (hit@5
0.992, MRR 0.983). Of the 13 hard documents, one page went to the VLM: the scanned table, which
Tesseract read at confidence 94 but with a 0.64 dictionary-word ratio. The VLM answered it, and
its checks pass as they did with the Tesseract text.

## Decision

1. **Keep `qwen2.5-vl:3b:4bit`** as the escalation model. On the pages it is used for (scans), no
   candidate reads more, and it alone reads chart values, the next gain open to the pipeline.
   GLM-OCR's lead comes from reading order on the two-column page and header and footer removal.
   Both pages are born-digital, which the router never escalates.
2. **`vlm_trial.py` is how a candidate is measured**, followed by the retrieval check with the
   candidate as `LLM_VLM_MODEL`. A model is adopted only when the check shows a gain and holds
   every slice.
3. Not adopted:
   - **Granite Docling V2:** not servable correctly on this stack.
   - **PaddleOCR-VL-1.8:** reads less, though at about four times the speed and half the memory.
   - **GLM-OCR:** no chart values, and LMForge does not serve it as a vision model.

## Consequences

- The LMForge host needs about 4.2 GB for the VLM, beside the chat, embedding and reranking models.
- An escalated page costs about 9 s cold on this machine. A page that sends the model into
  repetition costs up to 4,096 tokens (75 s here); the sampling profile's `repetition_penalty`
  and `max_tokens` are the levers.
- On this corpus the VLM reads one page in the check's 728 documents, so the choice moves retrieval
  little today. It matters once the VLM also reads picture regions (charts). There are many more
  of those, which makes PaddleOCR-VL's speed worth re-measuring.
- Open:
  - **The Ubuntu box:** no MLX. LMForge serves GGUF there through llama.cpp, so speed, memory and
    even output may differ. Not measured.
  - **Re-run the trial when** LMForge flags `glm_ocr` and `granite_docling` as vision models, a
    private hard-page set with many scans exists, or the VLM is applied to picture regions.
