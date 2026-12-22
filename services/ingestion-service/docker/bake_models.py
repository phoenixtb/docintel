"""
Build-time only: put every Hugging Face model ingestion-service loads into the image, at a pinned
revision, so that the service runs with HF_HUB_OFFLINE=1 and never downloads at run time.

An upstream change to one of these repositories would otherwise change chunk limits or domain
labels without a change here. To move to a newer revision: change it below, rebuild, and run the
retrieval check (`tests/integration/run_tests.py --retrieval-only --compare-baseline`).

The BM25 model must be the one rag-service queries with: its revision is the same in
services/rag-service/docker/bake_models.py (tests/scripts/test_baked_models.py checks it).

Docling's layout and TableFormer models are downloaded here too, at commits: docling itself asks
for the layout model's main branch and TableFormer's tag (tests/test_baked_docling_models.py
fails when a docling upgrade asks for other repositories or revisions).

Usage: python bake_models.py <models root>
"""

import shutil
import sys
from dataclasses import dataclass
from pathlib import Path


@dataclass(frozen=True)
class Model:
    repo: str
    revision: str  # a commit, never a branch
    folder: str  # under the models root
    files: tuple[str, ...]  # exactly these; weights only as safetensors


# The splitter's tokenizer (TokenAwareSplitter, SPLITTER_TOKENIZER): the one the embedding model
# uses, so that chunk limits are counted in its tokens.
SPLITTER_TOKENIZER = Model(
    repo="google-bert/bert-base-uncased",
    revision="86b5e0934494bd15c9632b12f734a8a67f723594",
    folder="bert-base-uncased",
    files=("config.json", "tokenizer.json", "tokenizer_config.json", "vocab.txt"),
)

# The zero-shot domain classifier (docintel_common.domain, DOMAIN_CLASSIFIER_MODEL).
DOMAIN_CLASSIFIER = Model(
    repo="MoritzLaurer/deberta-v3-base-zeroshot-v1.1-all-33",
    revision="613e8c52c33e2bc0677ada4ad760f693e5e0f581",
    folder="deberta-v3-base-zeroshot-v1.1-all-33",
    files=(
        "config.json",
        "model.safetensors",
        "added_tokens.json",
        "special_tokens_map.json",
        "spm.model",
        "tokenizer.json",
        "tokenizer_config.json",
    ),
)

# HybridChunker's default tokenizer. docling-core looks for it in DOCLING_ARTIFACTS_PATH under
# the folder name docling uses (`<org>--<name>`) and reads its chunk limit from there.
CHUNKER_TOKENIZER_REPO = "sentence-transformers/all-MiniLM-L6-v2"
CHUNKER_TOKENIZER_REVISION = "1110a243fdf4706b3f48f1d95db1a4f5529b4d41"

# The sparse (BM25) model. fastembed asks for the repository's main branch and cannot be given a
# commit, so the build downloads through fastembed into FASTEMBED_CACHE_PATH and fails unless what
# it got is this commit: an upstream change stops the build instead of changing the index.
BM25_REPO = "Qdrant/bm25"
BM25_REVISION = "22b8d2af71a76161e18dd432d2cee0eefa66e412"


@dataclass(frozen=True)
class DoclingModel:
    repo: str
    revision: str  # a commit, never a branch
    docling_asks_for: str  # what docling 2.159.1 downloads: a branch or a tag, which can move

    @property
    def folder(self) -> str:
        # Where docling looks under DOCLING_ARTIFACTS_PATH.
        return self.repo.replace("/", "--")


# What `docling-tools models download layout tableformer` fetches, as whole snapshots.
DOCLING_MODELS = (
    DoclingModel(
        repo="docling-project/docling-layout-heron",
        revision="8f39ad3c0b4c58e9c2d2c84a38465abf757272d8",
        docling_asks_for="main",
    ),
    DoclingModel(
        repo="docling-project/docling-layout-heron-onnx",
        revision="40bde044036bb181c130ddf6c51792187268748f",
        docling_asks_for="main",
    ),
    DoclingModel(
        repo="docling-project/docling-models",
        revision="fc0f2d45e2218ea24bce5045f58a389aed16dc23",
        docling_asks_for="v2.3.0",
    ),
)


def bake_bm25(cache: Path) -> None:
    from fastembed import SparseTextEmbedding

    SparseTextEmbedding(model_name=BM25_REPO, cache_dir=str(cache))
    snapshots = cache / ("models--" + BM25_REPO.replace("/", "--")) / "snapshots"
    got = sorted(p.name for p in snapshots.iterdir())
    if got != [BM25_REVISION]:
        raise SystemExit(f"{BM25_REPO}: got revision {got}, pinned {BM25_REVISION}")


def bake(root: Path) -> None:
    from docling_core.transforms.chunker.tokenizer.huggingface import download_tokenizer
    from huggingface_hub import snapshot_download

    for model in (SPLITTER_TOKENIZER, DOMAIN_CLASSIFIER):
        target = root / model.folder
        snapshot_download(
            repo_id=model.repo,
            revision=model.revision,
            local_dir=target,
            allow_patterns=list(model.files),
        )
        missing = [name for name in model.files if not (target / name).is_file()]
        if missing:
            raise SystemExit(f"{model.repo}@{model.revision}: missing {missing}")

    chunker = download_tokenizer(
        CHUNKER_TOKENIZER_REPO,
        output_dir=root / "docling",
        revision=CHUNKER_TOKENIZER_REVISION,
    )
    if not (chunker / "sentence_bert_config.json").is_file():
        raise SystemExit(f"{CHUNKER_TOKENIZER_REPO}: no sentence_bert_config.json (chunk limit)")

    for docling_model in DOCLING_MODELS:
        snapshot_download(
            repo_id=docling_model.repo,
            revision=docling_model.revision,
            local_dir=root / "docling" / docling_model.folder,
        )

    bake_bm25(root / "fastembed")

    # snapshot_download leaves a download cache beside the files; the image does not need it.
    for cache in [p for p in root.rglob(".cache") if p.is_dir()]:
        shutil.rmtree(cache)


if __name__ == "__main__":
    bake(Path(sys.argv[1]))
