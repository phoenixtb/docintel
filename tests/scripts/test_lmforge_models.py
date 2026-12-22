"""
Static tests: the LMForge setup pulls every model the stack asks LMForge for.

A model the services name but nobody pulled fails only at its first request: LMForge answers
503 "Model directory not found". For the VLM that went unnoticed, because ingestion-service
keeps a page's Tesseract text when the VLM gives none, so every escalated page was read without
it on a machine set up by this script.
"""

import pathlib
import re

REPO_ROOT = pathlib.Path(__file__).parent.parent.parent
SETUP = REPO_ROOT / "scripts" / "setup-lmforge.sh"
DEFAULTS = REPO_ROOT / "config" / "defaults.env"

# defaults.env key → the setup variable that is pulled for it
MODELS = {
    "LLM_MODEL": "CHAT_MODEL",
    "LLM_EMBED_MODEL": "EMBED_MODEL",
    "LLM_RERANK_MODEL": "RERANK_MODEL",
    "LLM_VLM_MODEL": "VLM_MODEL",
}


def _pulled_variables() -> set[str]:
    return set(re.findall(r'^_pull_if_missing "[^"]+" "\$(\w+)"$', SETUP.read_text(), re.MULTILINE))


def test_every_model_the_stack_asks_lmforge_for_has_a_default():
    defaults = DEFAULTS.read_text()
    for key in MODELS:
        assert re.search(rf"^{key}=\S+", defaults, re.MULTILINE), key


def test_the_setup_pulls_the_chat_embedding_reranking_and_vision_models():
    assert _pulled_variables() == set(MODELS.values())


def test_the_vision_model_pulled_is_the_one_ingestion_service_is_given():
    setup = SETUP.read_text()
    assert 'VLM_MODEL="$LLM_VLM_MODEL"' in setup
    # .env may choose another VLM, and compose passes .env's LLM_VLM_MODEL to ingestion-service.
    assert 'LLM_VLM_MODEL="${LLM_VLM_MODEL:-$_DEFAULT_VLM_MODEL}"' in setup
