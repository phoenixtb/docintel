"""The operator tool's command line; what it calls is tested against a real Qdrant in docintel-common."""

from unittest.mock import MagicMock, patch

import pytest

from src.tools import vector_schema


@pytest.fixture(autouse=True)
def tool_environment():
    with patch("src.tools.vector_schema.get_settings", return_value=MagicMock(llm_embed_dim=8)), \
         patch("src.tools.vector_schema.qdrant_client", return_value=MagicMock()):
        yield


def test_check_lists_collections_and_exits_1_when_one_differs(capsys) -> None:
    found = {"documents_a": [], "documents_b": ["sparse vector 'text-sparse' has no IDF modifier"]}
    with patch("src.tools.vector_schema.tenant_collection_problems", return_value=found):
        status = vector_schema.main(["check"])

    assert status == 1
    assert capsys.readouterr().out.splitlines() == [
        "documents_a: ok",
        "documents_b: sparse vector 'text-sparse' has no IDF modifier",
    ]


def test_check_exits_0_when_every_collection_conforms() -> None:
    with patch("src.tools.vector_schema.tenant_collection_problems", return_value={"documents_a": []}):
        assert vector_schema.main(["check"]) == 0


def test_recreate_does_nothing_without_yes(capsys) -> None:
    with patch("src.tools.vector_schema.recreate_tenant_collection") as recreate:
        status = vector_schema.main(["recreate", "a"])

    assert status == 2
    recreate.assert_not_called()
    assert "--yes" in capsys.readouterr().out


def test_recreate_takes_tenant_ids_or_collection_names_and_reports_what_it_skipped(capsys) -> None:
    with patch(
        "src.tools.vector_schema.recreate_tenant_collection",
        side_effect=[5, ValueError("documents_b conforms; nothing to re-create")],
    ) as recreate:
        status = vector_schema.main(["recreate", "documents_a", "b", "--yes"])

    assert status == 1
    assert [call.args[1] for call in recreate.call_args_list] == ["a", "b"]
    assert capsys.readouterr().out.splitlines() == [
        "documents_a: re-created, 5 points dropped; reprocess its documents",
        "skipped: documents_b conforms; nothing to re-create",
    ]
