"""Independent verifier for ChronoVault row inclusion proofs.

Re-implements the commitment scheme of docs/design/merkle.md with the `blake3` package and nothing
from the engine. Every check below must pass for a proof to be accepted:

1. each committed chunk hashes to a leaf that climbs its Merkle path to the partition tree root;
2. the partition root binds partition name, row count and tree root;
3. the partition root and every symbol dictionary climb to the table's Merkle root;
4. the table root climbs to the database root, which with K yields the snapshot hash;
5. the decoded row values equal the claimed values;
6. optionally, the snapshot hash equals a value the caller trusts (published, signed, ...).
"""

from __future__ import annotations

import base64
import struct
from typing import Any

from blake3 import blake3

NULL_LONG = -(2**63)
NULL_INT = -(2**31)
VARCHAR_NULL = 1 << 63
WIDTH = {"TIMESTAMP_NS": 8, "LONG": 8, "DOUBLE": 8, "INT": 4, "SYMBOL": 4, "BOOLEAN": 1, "BYTE": 1, "VARCHAR": 8}


class ProofError(ValueError):
    pass


def h(*parts: bytes) -> bytes:
    x = blake3()
    for p in parts:
        x.update(p)
    return x.digest()


def leaf(stream: int, chunk: int, data: bytes) -> bytes:
    return h(b"\x00", struct.pack("<II", stream, chunk), data)


def node(left: bytes, right: bytes) -> bytes:
    return h(b"\x01", left, right)


def climb(start: bytes, path: list[dict[str, str]]) -> bytes:
    cur = start
    for step in path:
        sib = bytes.fromhex(step["h"])
        cur = node(sib, cur) if step["side"] == "L" else node(cur, sib)
    return cur


def _name(n: str) -> bytes:
    b = n.encode("utf-8")
    return struct.pack("<H", len(b)) + b


def partition_root(name: str, rows: int, tree_root: bytes) -> bytes:
    return h(b"\x02", _name(name), struct.pack("<Q", rows), tree_root)


def table_root(name: str, merkle_root: bytes) -> bytes:
    return h(b"\x03", _name(name), merkle_root)


def db_root(merkle_root: bytes) -> bytes:
    return h(b"\x04", merkle_root)


def snapshot_hash(k: int, root: bytes) -> bytes:
    return h(b"\x05", struct.pack("<q", k), root)


def symbol_dict_hash(column: int, values: list[str]) -> bytes:
    parts = [b"\x06", struct.pack("<I", column)]
    for v in values:
        b = v.encode("utf-8")
        parts += [struct.pack("<I", len(b)), b]
    return h(*parts)


def _range(streams: dict[int, dict[int, bytes]], si: int, start: int, end: int, chunk: int) -> bytes:
    out = bytearray()
    for c in range(start // chunk, (end - 1) // chunk + 1 if end > start else start // chunk):
        data = streams.get(si, {}).get(c)
        if data is None:
            raise ProofError(f"proof is missing chunk {c} of stream {si}")
        lo = max(start, c * chunk) - c * chunk
        hi = min(end, (c + 1) * chunk) - c * chunk
        out += data[lo:hi]
    return bytes(out)


def decode_values(proof: dict[str, Any]) -> dict[str, Any]:
    """Decodes the proven row from the committed chunk bytes (not from the claimed values)."""
    chunk = int(proof["chunk_size"])
    row = int(proof["projected_row"])
    streams: dict[int, dict[int, bytes]] = {}
    for c in proof["chunks"]:
        streams.setdefault(int(c["stream"]), {})[int(c["chunk"])] = base64.b64decode(c["data_b64"])
    out: dict[str, Any] = {}
    for col in proof["columns"]:
        t, si, name = col["type"], int(col["stream"]), col["name"]
        if t == "VARCHAR":
            end = struct.unpack("<Q", _range(streams, si, row * 8, row * 8 + 8, chunk))[0]
            start = 0 if row == 0 else struct.unpack("<Q", _range(streams, si, row * 8 - 8, row * 8, chunk))[0] & ~VARCHAR_NULL
            if end & VARCHAR_NULL:
                out[name] = None
            else:
                out[name] = _range(streams, si + 1, start, end, chunk).decode("utf-8") if end > start else ""
            continue
        w = WIDTH[t]
        raw = _range(streams, si, row * w, row * w + w, chunk)
        if t in ("TIMESTAMP_NS", "LONG"):
            out[name] = struct.unpack("<q", raw)[0]
        elif t == "DOUBLE":
            out[name] = struct.unpack("<d", raw)[0]
        elif t == "INT":
            out[name] = struct.unpack("<i", raw)[0]
        elif t == "SYMBOL":
            sid = struct.unpack("<i", raw)[0]
            vals = proof["symbol_dicts"][name]["values"]
            out[name] = None if sid < 0 else vals[sid]
        else:
            out[name] = struct.unpack("<b", raw)[0]
    return out


def _same(a: Any, b: Any) -> bool:
    if isinstance(a, float) and isinstance(b, (int, float)):
        return a == float(b) or (a != a and b != b)
    return a == b


def verify_proof(proof: dict[str, Any], trusted_snapshot_hash: str | None = None) -> dict[str, Any]:
    """Verifies a `PROVE ROW` proof. Returns a report; raises ProofError on any failure."""
    pp, tp = proof["partition_proof"], proof["table_proof"]
    tree_root = bytes.fromhex(pp["tree_root"])
    if not proof["chunks"]:
        raise ProofError("proof contains no chunks")
    for c in proof["chunks"]:
        lf = leaf(int(c["stream"]), int(c["chunk"]), base64.b64decode(c["data_b64"]))
        if climb(lf, c["path"]) != tree_root:
            raise ProofError(f"chunk {c['chunk']} of stream {c.get('stream_name', c['stream'])} does not climb to the partition tree root")
    proot = partition_root(pp["name"], int(pp["rows"]), tree_root)
    if proot.hex() != pp["root"]:
        raise ProofError("partition root does not bind name/rows/tree root")
    table_merkle = bytes.fromhex(tp["merkle_root"])
    if climb(proot, pp["path"]) != table_merkle:
        raise ProofError("partition root does not climb to the table Merkle root")
    for name, sd in proof["symbol_dicts"].items():
        if climb(symbol_dict_hash(int(sd["column"]), sd["values"]), sd["path"]) != table_merkle:
            raise ProofError(f"symbol dictionary {name} does not climb to the table Merkle root")
    troot = table_root(tp["name"], table_merkle)
    if troot.hex() != tp["root"]:
        raise ProofError("table root does not bind name and Merkle root")
    dbr = db_root(climb(troot, tp["path"]))
    if dbr.hex() != proof["db_root"]:
        raise ProofError("table root does not climb to the database root")
    snap = snapshot_hash(int(proof["k"]), dbr)
    if snap.hex() != proof["snapshot_hash"]:
        raise ProofError("snapshot hash does not match K and database root")
    if trusted_snapshot_hash is not None and snap.hex() != trusted_snapshot_hash:
        raise ProofError("snapshot hash differs from the trusted value")
    decoded = decode_values(proof)
    for k, v in proof["values"].items():
        if k not in decoded:
            raise ProofError(f"column {k} is not covered by the proof")
        if not _same(decoded[k], v):
            raise ProofError(f"claimed {k}={v!r} but committed bytes decode to {decoded[k]!r}")
    return {"status": "PASS", "table": proof["table"], "partition": pp["name"], "k": proof["k"],
            "snapshot_hash": snap.hex(), "values": decoded, "chunks_checked": len(proof["chunks"]),
            "trusted": trusted_snapshot_hash is not None}
