"""
Checks the evidence spans of queries.yaml against the documents the retrieval check seeds.

A span has to be a verbatim copy (after evidence.normalise) of text in a document the
question names in `relevant_docs`, or, for a question that names none, in any seeded
document; an `evidence` span has at least four words; no span is just words of its question.
A span that fails here could never be found by the pipeline, so it would read as a miss.

The seeded documents are written by data-loader's own adapter, the code that seeds them:

    cd services/data-loader && uv run --frozen python - <<'EOF' DIR
    import sys; from pathlib import Path
    from src.adapters.huggingface import DATASET_CONFIGS, _load_dataset_sync
    for key, n in {"techqa": 100, "hr_policies": 600, "cuad": 15}.items():   # config.seed_samples
        for f in _load_dataset_sync(DATASET_CONFIGS[key], n, "e2e"):
            (Path(sys.argv[1]) / f.filename).write_bytes(f.content)
    EOF

Usage: uv run --frozen python check_evidence.py --corpus DIR [--config queries.yaml]
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

import yaml

from evidence import normalise

MIN_EVIDENCE_WORDS = 4


def problems(config: dict, corpus: dict[str, str]) -> list[str]:
    found: list[str] = []
    for suite in config["suites"]:
        for query in suite["queries"]:
            spans = query.get("evidence") or []
            phrases = query.get("relevant_text") or []
            if not spans and not phrases:
                continue
            where = f"{suite['name']} :: {query['question']}"
            patterns = [p.lower() for p in query.get("relevant_docs") or []]
            files = {name: text for name, text in corpus.items() if any(p in name.lower() for p in patterns)}
            if patterns and not files:
                found.append(f"no seeded document matches relevant_docs {patterns}: {where}")
                continue
            question = normalise(query["question"])
            for span in [*spans, *phrases]:
                wanted = normalise(span)
                if span in spans and len(wanted.split()) < MIN_EVIDENCE_WORDS:
                    found.append(f"shorter than {MIN_EVIDENCE_WORDS} words ({span!r}): {where}")
                if wanted in question:
                    found.append(f"only words of the question ({span!r}): {where}")
                if not any(wanted in text for text in (files or corpus).values()):
                    found.append(f"not in {'the named documents' if files else 'any seeded document'} ({span!r}): {where}")
    return found


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[1])
    parser.add_argument("--corpus", required=True, help="Folder of the seeded documents (searched recursively)")
    parser.add_argument("--config", default=str(Path(__file__).with_name("queries.yaml")))
    args = parser.parse_args()
    corpus = {p.name: normalise(p.read_text(errors="replace")) for p in Path(args.corpus).rglob("*") if p.is_file()}
    if not corpus:
        print(f"no documents under {args.corpus}")
        return 1
    found = problems(yaml.safe_load(Path(args.config).read_text()), corpus)
    for problem in found:
        print(f"- {problem}")
    print(f"{len(found)} problem(s) in the evidence of {args.config} against {len(corpus)} documents")
    return 1 if found else 0


if __name__ == "__main__":
    sys.exit(main())
