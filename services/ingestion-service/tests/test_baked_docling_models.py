"""
The image bakes Docling's layout and TableFormer models at commits (docker/bake_models.py), in the
folders docling loads them from. docling itself asks for a branch and a tag; when an upgrade asks
for other repositories or revisions, this fails and the pins are moved on purpose.
"""

import importlib.util
from pathlib import Path

import docling.models.stages.table_structure.table_structure_model as table_structure_model
import docling.utils.model_downloader as model_downloader

_BAKE_PATH = Path(__file__).resolve().parents[1] / "docker" / "bake_models.py"
_spec = importlib.util.spec_from_file_location("ingestion_bake_models", _BAKE_PATH)
bake = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(bake)


def _what_docling_downloads(tmp_path: Path, monkeypatch) -> set[tuple[str, str, str]]:
    calls: set[tuple[str, str, str]] = set()

    def record(repo_id, local_dir=None, revision=None, **kwargs):
        calls.add((repo_id, revision, Path(local_dir).name))
        return Path(local_dir)

    monkeypatch.setattr(model_downloader, "download_hf_model", record)
    monkeypatch.setattr(table_structure_model, "download_hf_model", record)
    # The same selection as `docling-tools models download layout tableformer`.
    model_downloader.download_models(
        output_dir=tmp_path,
        with_layout=True,
        with_tableformer=True,
        with_form_field_classifier=False,
        with_code_formula=False,
        with_picture_classifier=False,
        with_rapidocr=False,
    )
    return calls


def test_the_image_bakes_the_docling_models_docling_asks_for_in_the_folders_it_reads(
    tmp_path, monkeypatch
) -> None:
    baked = {(m.repo, m.docling_asks_for, m.folder) for m in bake.DOCLING_MODELS}
    assert _what_docling_downloads(tmp_path, monkeypatch) == baked
