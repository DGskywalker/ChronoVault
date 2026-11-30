"""`chronovault-py` command line."""

from __future__ import annotations

import argparse
import json
import os
import sys

from .client import ChronoVault, QueryError
from .verify import ProofError, verify_proof


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(prog="chronovault-py")
    p.add_argument("--url", default=os.environ.get("CHRONOVAULT_URL", "http://localhost:9000"))
    sub = p.add_subparsers(dest="cmd", required=True)
    q = sub.add_parser("query", help="run SQL and print JSON")
    q.add_argument("sql")
    q.add_argument("--limit", type=int)
    w = sub.add_parser("write", help="send a line-protocol file over HTTP")
    w.add_argument("file")
    pr = sub.add_parser("prove", help="fetch a row inclusion proof")
    pr.add_argument("table")
    pr.add_argument("key", nargs="+")
    pr.add_argument("-o", "--out")
    v = sub.add_parser("verify-proof", help="verify a proof file offline")
    v.add_argument("file")
    v.add_argument("--trusted-hash")
    sub.add_parser("health")
    a = p.parse_args(argv)
    try:
        if a.cmd == "verify-proof":
            with open(a.file) as f:
                print(json.dumps(verify_proof(json.load(f), a.trusted_hash), indent=2))
            return 0
        db = ChronoVault(a.url)
        if a.cmd == "query":
            r = db.query(a.sql, limit=a.limit)
            print(json.dumps({"columns": r.names, "rows": r.rows, "result": r.result, "message": r.message, "plan": r.plan}, indent=2))
        elif a.cmd == "write":
            with open(a.file) as f:
                print(json.dumps(db.write(f.read())))
        elif a.cmd == "prove":
            key = [int(x) if x.lstrip("-").isdigit() else x for x in a.key]
            proof = db.prove_row(a.table, key)
            text = json.dumps(proof, indent=2)
            if a.out:
                with open(a.out, "w") as f:
                    f.write(text)
            else:
                print(text)
        elif a.cmd == "health":
            ok = db.health()
            print("ok" if ok else "down")
            return 0 if ok else 1
    except (QueryError, ProofError) as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":  # pragma: no cover
    sys.exit(main())
