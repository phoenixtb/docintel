"""
Static-parse tests: the qdrant container cannot start around its storage check.

Qdrant reads the storage of the previous minor version only and does not check that
itself, so the container starts through config/qdrant/storage-guard.sh. These tests pin
the wiring that makes the check see what Qdrant will see: the same volume, the version of
the image, and no overlay that replaces either.
"""

import pathlib

import yaml

REPO_ROOT = pathlib.Path(__file__).parent.parent.parent
QDRANT = yaml.safe_load((REPO_ROOT / "docker-compose.yml").read_text())["services"]["qdrant"]


def test_qdrant_starts_through_the_guard_with_the_images_own_command():
    # `./entrypoint.sh` is the Cmd of qdrant/qdrant; setting `entrypoint` clears it.
    assert QDRANT["entrypoint"] == ["bash", "/guard/storage-guard.sh", "run", "./entrypoint.sh"]
    assert "command" not in QDRANT


def test_the_guard_is_mounted_read_only_as_a_directory():
    assert "./config/qdrant:/guard:ro" in QDRANT["volumes"]
    assert (REPO_ROOT / "config/qdrant/storage-guard.sh").is_file()


def test_the_guard_is_told_the_version_of_the_image():
    tag = QDRANT["image"].split(":", 1)[1]
    assert f"QDRANT_VERSION={tag}" in QDRANT["environment"]


def test_the_storage_is_where_the_guard_looks_for_it():
    assert "qdrant-data:/qdrant/storage" in QDRANT["volumes"]
    assert not any(str(e).startswith("QDRANT_STORAGE_DIR=") for e in QDRANT["environment"])
    assert not any(str(e).startswith("QDRANT__STORAGE__STORAGE_PATH=") for e in QDRANT["environment"])


def test_no_overlay_redefines_the_qdrant_service():
    for overlay in REPO_ROOT.glob("docker-compose.*.yml"):
        services = (yaml.safe_load(overlay.read_text()) or {}).get("services") or {}
        assert "qdrant" not in services, overlay.name
