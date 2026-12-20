"""
Every module under src/ must import cleanly.

Python 3.14 evaluates an annotation only when something reads it, but FastAPI
(route handlers), pydantic (model fields) and Haystack (`@component` run
methods) read theirs while the module is imported. An annotation there that
names something imported only under `if TYPE_CHECKING:` passes mypy and raises
NameError at import, and a module no other test imports would ship broken.
Annotations nothing reads are not covered by this test.
"""

import importlib
import pkgutil

import pytest

import src


def _all_modules() -> list[str]:
    return sorted(m.name for m in pkgutil.walk_packages(src.__path__, prefix="src."))


@pytest.mark.unit
@pytest.mark.parametrize("module_name", _all_modules())
def test_module_imports_cleanly(module_name: str) -> None:
    importlib.import_module(module_name)
