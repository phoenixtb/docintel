"""
ingestion-service and rag-service carry the models they load, at pinned revisions, and run
offline; no service can replace a model another one loads; the ingestion image ships no build
tools. Static reads of the Dockerfiles, compose and the bake scripts: no Docker daemon.
"""

import importlib.util
import re
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
INGESTION = ROOT / "services" / "ingestion-service"
RAG = ROOT / "services" / "rag-service"


def _module(path: Path):
    spec = importlib.util.spec_from_file_location(path.parent.parent.name.replace("-", "_") + "_bake", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


INGESTION_BAKE = _module(INGESTION / "docker" / "bake_models.py")
RAG_BAKE = _module(RAG / "docker" / "bake_models.py")


def _final_stage(dockerfile: Path) -> str:
    """The text from the last FROM on: what the running image is made of."""
    text = dockerfile.read_text()
    return text[text.rindex("\nFROM ") :]


def _env(stage: str) -> dict[str, str]:
    """ENV assignments of a stage, continuation lines joined."""
    joined = stage.replace("\\\n", " ")
    env: dict[str, str] = {}
    for line in joined.splitlines():
        if line.startswith("ENV "):
            env.update(dict(re.findall(r"(\w+)=(\S+)", line)))
    return env


def _compose() -> dict:
    return yaml.safe_load((ROOT / "docker-compose.yml").read_text())


def test_every_pinned_revision_is_a_commit_not_a_branch() -> None:
    revisions = [
        INGESTION_BAKE.SPLITTER_TOKENIZER.revision,
        INGESTION_BAKE.DOMAIN_CLASSIFIER.revision,
        INGESTION_BAKE.CHUNKER_TOKENIZER_REVISION,
        INGESTION_BAKE.BM25_REVISION,
        RAG_BAKE.BM25_REVISION,
        *(m.revision for m in INGESTION_BAKE.DOCLING_MODELS),
    ]
    assert all(re.fullmatch(r"[0-9a-f]{40}", r) for r in revisions), revisions


def test_queries_are_embedded_with_the_bm25_model_the_documents_were_indexed_with() -> None:
    assert (RAG_BAKE.BM25_REPO, RAG_BAKE.BM25_REVISION) == (INGESTION_BAKE.BM25_REPO, INGESTION_BAKE.BM25_REVISION)


def test_the_classifier_is_baked_as_safetensors_only() -> None:
    files = INGESTION_BAKE.DOMAIN_CLASSIFIER.files
    assert "model.safetensors" in files
    assert not [f for f in files if f.endswith((".bin", ".pt", ".pkl"))], "pickled weights run code on load"


def test_the_ingestion_image_runs_offline_on_the_models_it_bakes() -> None:
    env = _env(_final_stage(INGESTION / "Dockerfile"))
    assert env["HF_HUB_OFFLINE"] == "1" and env["TRANSFORMERS_OFFLINE"] == "1"
    assert env["SPLITTER_TOKENIZER"] == f"/opt/models/{INGESTION_BAKE.SPLITTER_TOKENIZER.folder}"
    assert env["DOMAIN_CLASSIFIER_MODEL"] == f"/opt/models/{INGESTION_BAKE.DOMAIN_CLASSIFIER.folder}"
    # docling-core finds the chunker's tokenizer in Docling's artifacts folder.
    assert env["DOCLING_ARTIFACTS_PATH"] == "/opt/models/docling"
    assert env["FASTEMBED_CACHE_PATH"] == "/opt/models/fastembed"


def test_the_rag_image_runs_offline_on_the_bm25_model_it_bakes() -> None:
    env = _env((RAG / "Dockerfile").read_text())
    assert env["HF_HUB_OFFLINE"] == "1"
    assert env["FASTEMBED_CACHE_PATH"] == "/opt/models/fastembed"


def test_baked_models_are_not_writable_by_the_service_user() -> None:
    for dockerfile in (INGESTION / "Dockerfile", RAG / "Dockerfile"):
        text = dockerfile.read_text()
        assert "chmod -R a+rX,go-w /opt/models" in text, dockerfile
        assert "0777" not in text, dockerfile


def test_the_data_loader_dataset_cache_is_writable_by_its_service_user_only() -> None:
    text = (ROOT / "services" / "data-loader" / "Dockerfile").read_text()
    assert "0777" not in text
    assert re.search(r"chown 1001:0 /opt/hf-cache\b", text)
    assert re.search(r"chmod 0770 /opt/hf-cache\b", text)
    assert re.search(r"^USER 1001$", text, re.MULTILINE)


def test_the_ingestion_image_ships_no_compiler_git_or_curl() -> None:
    stage = _final_stage(INGESTION / "Dockerfile")
    for tool in ("build-essential", "git", "curl"):
        assert not re.search(rf"^\s+{tool}\b", stage, re.MULTILINE), tool
    healthcheck = _compose()["services"]["ingestion-service"]["healthcheck"]["test"]
    assert "curl" not in " ".join(healthcheck)


def test_compose_leaves_the_model_paths_to_the_images() -> None:
    # A path set in compose replaces the image's and points at a folder the image does not have.
    owned = {"DOCLING_ARTIFACTS_PATH", "SPLITTER_TOKENIZER", "DOMAIN_CLASSIFIER_MODEL", "FASTEMBED_CACHE_PATH"}
    owned |= {"HF_HOME", "HF_HUB_OFFLINE", "TRANSFORMERS_OFFLINE"}
    for path in sorted(ROOT.glob("docker-compose*.yml")):
        services = (yaml.safe_load(path.read_text()) or {}).get("services", {})
        for name in ("ingestion-service", "rag-service"):
            env = services.get(name, {}).get("environment", [])
            keys = set(env) if isinstance(env, dict) else {str(e).split("=", 1)[0] for e in env}
            assert not keys & owned, (path.name, name, sorted(keys & owned))


def test_no_model_cache_is_shared_between_services() -> None:
    services = _compose()["services"]
    assert "volumes" not in services["ingestion-service"]
    assert "volumes" not in services["rag-service"]
    holders = [name for name, svc in services.items() for v in svc.get("volumes", []) if "hf-cache" in str(v)]
    assert holders == ["data-loader"]
