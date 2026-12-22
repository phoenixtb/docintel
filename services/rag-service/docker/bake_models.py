"""
Build-time only: put the BM25 model rag-service embeds queries with into the image, so that the
service runs with HF_HUB_OFFLINE=1 and never downloads at run time.

It must be the model ingestion-service indexed with: the revision is the same in
services/ingestion-service/docker/bake_models.py (tests/scripts/test_baked_models.py checks it).
fastembed asks for the repository's main branch and cannot be given a commit, so the build fails
unless what it downloaded is the pinned commit.

Usage: python bake_models.py <fastembed cache>
"""

import sys
from pathlib import Path

BM25_REPO = "Qdrant/bm25"
BM25_REVISION = "22b8d2af71a76161e18dd432d2cee0eefa66e412"


def bake_bm25(cache: Path) -> None:
    from fastembed import SparseTextEmbedding

    SparseTextEmbedding(model_name=BM25_REPO, cache_dir=str(cache))
    snapshots = cache / ("models--" + BM25_REPO.replace("/", "--")) / "snapshots"
    got = sorted(p.name for p in snapshots.iterdir())
    if got != [BM25_REVISION]:
        raise SystemExit(f"{BM25_REPO}: got revision {got}, pinned {BM25_REVISION}")


if __name__ == "__main__":
    bake_bm25(Path(sys.argv[1]))
