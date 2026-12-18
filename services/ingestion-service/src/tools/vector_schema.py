"""
Operator tool for tenant vector collections.

    python -m src.tools.vector_schema check
    python -m src.tools.vector_schema recreate <tenant> [<tenant> ...] --yes

``check`` lists every tenant collection and how it differs from the schema of
docs/contracts/vector-store.md; it exits 1 if any differs. ``recreate`` deletes a tenant's
collection and creates an empty conforming one. The tenant's vectors are gone after it: its
documents have to be reprocessed. It refuses a collection that already conforms, and does
nothing without ``--yes``.
"""

import argparse
import sys

from docintel_common.vector_store import (
    TENANT_COLLECTION_PREFIX,
    recreate_tenant_collection,
    tenant_collection_name,
    tenant_collection_problems,
)

from ..config import get_settings
from ..stores import qdrant_client


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="python -m src.tools.vector_schema", description=__doc__.split("\n\n")[0])
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("check", help="list tenant collections and their differences from the schema")
    again = commands.add_parser("recreate", help="replace non-conforming collections by empty conforming ones")
    again.add_argument("tenants", nargs="+", help="tenant ids (the collection name without 'documents_')")
    again.add_argument("--yes", action="store_true", help="really delete the tenants' vectors")
    args = parser.parse_args(argv)

    cfg = get_settings()
    client = qdrant_client(cfg)
    out = sys.stdout.write

    if args.command == "check":
        found = tenant_collection_problems(client, cfg.llm_embed_dim)
        for name, problems in found.items():
            out(f"{name}: {'ok' if not problems else '; '.join(problems)}\n")
        if not found:
            out("no tenant collections\n")
        return 1 if any(found.values()) else 0

    if not args.yes:
        out("recreate deletes the vectors of: " + ", ".join(args.tenants) + ". Run again with --yes.\n")
        return 2
    status = 0
    for tenant in args.tenants:
        tenant_id = tenant.removeprefix(TENANT_COLLECTION_PREFIX)
        try:
            dropped = recreate_tenant_collection(client, tenant_id, cfg.llm_embed_dim)
            out(f"{tenant_collection_name(tenant_id)}: re-created, {dropped} points dropped; reprocess its documents\n")
        except ValueError as e:
            out(f"skipped: {e}\n")
            status = 1
    return status


if __name__ == "__main__":
    raise SystemExit(main())
