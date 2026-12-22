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
  each read by the model alone, with at most 4,096 tokens.
- **Scoring:** each document's pages are joined into one text and scored with:
  - its parse checks (one text is easier for `near` and `order` than the pipeline's chunks; no
    result here depends on that);
  - the evidence spans of its questions;
  - the numbers written that are not in that document (its text layer and the text its images
    hold).
- **Coverage:** every page is read, not only those the router escalates. Only the three scans are
  pages the router sends to a VLM.
- **Prompts:** each model gets the one it was trained for: ingestion's own prompt, `OCR:`,
  `Text Recognition:` or `Convert this page to docling.`
- **Sampling, two settings:**
  - greedy (temperature 0, no penalties);
  - production, what ingestion-service sends: Qwen's built-in profile (temperature 0.1, top-p
    0.9, frequency penalty 0.3, repetition penalty 1.15), else temperature 0.1.
- **Times and peak memory** come from greedy runs in mlx-vlm 0.8.1 (the library LMForge's MLX
  engine runs), in a fresh process. LMForge caches work for an image it has seen, and unloading
  the model does not clear that cache, so later runs through it report a fraction of the time.
  On the scans, production and greedy runs write the same number of tokens, so the times carry
  over.
- **Serving path:** LMForge cannot serve Granite Docling or GLM-OCR (below), so those two ran in
  mlx-vlm only.
- Then the retrieval check (`run_tests.py --retrieval-only --compare-baseline`) ran with the
  incumbent present.

## Results

| Model (MLX) | Scans: checks, evidence (n = 3) | All 14 pages, greedy: checks, evidence | All pages, production sampling | Median s/page (scans) | Peak memory |
|---|---|---|---|---|---|
| Qwen2.5-VL 3B, 4-bit (incumbent) | 7/7, 6/6 | 29/34, 24/24 | 26/34, 21/24 | 8.8 (8.5) | 4.2 GB |
| GLM-OCR, 8-bit | 7/7, 6/6 | 30/34, 21/24 | 30/34, 21/24 | 6.2 (5.9) | 2.8 GB |
| PaddleOCR-VL-1.8, 8-bit | 7/7, 6/6 | 26/34, 20/24 | 27/34, 21/24 | 2.4 (2.4) | 2.0 GB |
| Granite Docling V2 500M | 4/7, 4/6 | 12/34, 11/24 | not run | 0.9 (1.0) | 2.0 GB |

- **No model wrote a number** not in the page's document, in any run.
- **Scans:** Qwen, GLM-OCR and PaddleOCR-VL tie. PaddleOCR-VL takes 2.4 s a scan against Qwen's
  8.5 s, with half the memory.
- **The chart:** Qwen with greedy sampling is the only reader of its values. Under production
  sampling Qwen leaves them out and misspells a word ("counteded"). The penalties that break
  loops also penalise the repeated tokens a faithful transcription needs.
- **Dense pages:** on the page whose body repeats one filler sentence, Qwen, GLM-OCR and
  PaddleOCR-VL all loop to 4,096 tokens under greedy sampling (75 s, 55 s, 22 s). None writes the
  sentence the next page completes. Qwen's production sampling stops at 509 tokens.
- **Born-digital pages:** GLM-OCR also gets the two-column reading order and drops the running
  header and footer. The router never escalates these pages.
- **Granite Docling V2** answered plain text that ends after a page's title and caption, never
  DocTags and never the table. Through LMForge it is refused as "not a vision model": LMForge's
  model-type list knows neither `granite_docling` nor `glm_ocr`.

With the incumbent present, the retrieval check held the baseline with the same figures (hit@5
0.992, MRR 0.983). Of the 13 hard documents, the scanned table was the only one whose chunks came
from the VLM. Its checks pass as they did with the Tesseract text.

## Decision

1. **Keep `qwen2.5-vl:3b:4bit`.** On the pages the router escalates, the three working models tie,
   on three scans. A tie does not pay for a switch: a new profile, a new pull on every host, a new
   baseline.
   - Qwen alone can read chart values, the next gain open to the pipeline, though only with greedy
     sampling.
   - PaddleOCR-VL is the strongest alternative: about 3.5 times faster on scans, half the memory.
2. **`vlm_trial.py` is how a candidate is measured**, followed by the retrieval check with the
   candidate as `LLM_VLM_MODEL`. A model is adopted only when the check shows a gain and holds
   every slice.
3. **Not adopted:** Granite Docling V2 (not servable correctly on this stack); GLM-OCR (LMForge
   does not serve it as a vision model; no gain on scans).

## Consequences

- The LMForge host needs about 4.2 GB for the VLM, beside the chat, embedding and reranking models.
- An escalated page costs about 8.5 s cold on this machine.
- Production sampling avoids loops but loses chart values. The VLM is not yet sent chart regions,
  so today this costs nothing. Sending them needs a sampling change measured with `vlm_trial.py`.
- On this corpus the VLM reads one page in the check's 728 documents, so the model choice moves
  retrieval little today.
- Open:
  - **The Ubuntu box:** no MLX. LMForge serves GGUF there through llama.cpp, so speed, memory and
    even output may differ. Not measured.
  - **Re-run the trial when** the VLM is applied to picture regions (more calls, so PaddleOCR-VL's
    speed counts), a private hard-page set with many scans exists, or LMForge serves `glm_ocr` and
    `granite_docling` as vision models.
