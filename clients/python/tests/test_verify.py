import base64
import copy
import json

import pytest

from chronovault import ChronoVault, ProofError, verify_proof
from chronovault import verify as V


@pytest.fixture(scope="module")
def db(server):
    db = ChronoVault(server["url"])
    db.execute("CREATE TABLE fills (venue SYMBOL, fill_id LONG, px DOUBLE, qty INT, note VARCHAR, live BOOLEAN) KEY(venue, fill_id)")
    rows = ",".join(
        f"('V{i % 3}', {i}, {100 + i * 0.01}, {i % 50}, {'NULL' if i % 7 == 0 else repr('n' + 'x' * (i % 40))}, {str(i % 2 == 0).lower()}, '2024-03-0{1 + i % 2}T10:{i % 60:02d}:00Z')"
        for i in range(3000))
    db.query(f"INSERT INTO fills VALUES {rows}")
    db.query("INSERT INTO fills CORRECTION LATE_PRINT 'fix' VALUES ('V1', 1000, 999.5, 1, 'fixed', true, '2024-03-01T10:40:00Z')")
    return db


def test_proof_verifies_and_matches_snapshot(db):
    snap = db.snapshot("py_s1")
    # a proof at the snapshot's K must reproduce the snapshot hash the server published
    proof = db.prove_row("fills", ["V1", 1000], as_of=snap["k"])
    rep = verify_proof(proof, trusted_snapshot_hash=snap["hash"])
    assert rep["status"] == "PASS" and rep["trusted"]
    assert rep["values"]["px"] == 999.5 and rep["values"]["note"] == "fixed" and rep["values"]["venue"] == "V1"
    for key in (["V0", 3], ["V1", 7], ["V2", 2999], ["V0", 0]):
        assert verify_proof(db.prove_row("fills", key))["status"] == "PASS"


def test_tampering_is_detected(db):
    proof = db.prove_row("fills", ["V1", 1000])
    bad = copy.deepcopy(proof)
    bad["values"]["px"] = 1.0
    with pytest.raises(ProofError, match="claimed px"):
        verify_proof(bad)
    bad = copy.deepcopy(proof)
    d = bytearray(base64.b64decode(bad["chunks"][0]["data_b64"]))
    d[0] ^= 1
    bad["chunks"][0]["data_b64"] = base64.b64encode(bytes(d)).decode()
    with pytest.raises(ProofError, match="does not climb"):
        verify_proof(bad)
    bad = copy.deepcopy(proof)
    bad["partition_proof"]["rows"] += 1
    with pytest.raises(ProofError, match="partition root"):
        verify_proof(bad)
    bad = copy.deepcopy(proof)
    next(iter(bad["symbol_dicts"].values()))["values"][0] = "EVIL"
    with pytest.raises(ProofError, match="symbol dictionary"):
        verify_proof(bad)
    bad = copy.deepcopy(proof)
    bad["k"] += 1
    with pytest.raises(ProofError, match="snapshot hash"):
        verify_proof(bad)
    bad = copy.deepcopy(proof)
    bad["table_proof"]["name"] = "other"
    with pytest.raises(ProofError, match="table root"):
        verify_proof(bad)
    bad = copy.deepcopy(proof)
    bad["table_proof"]["path"] = bad["table_proof"]["path"] + [{"h": "00" * 32, "side": "L"}]
    with pytest.raises(ProofError, match="database root"):
        verify_proof(bad)
    bad = copy.deepcopy(proof)
    bad["partition_proof"]["path"] = [{"h": "11" * 32, "side": "R"}] + bad["partition_proof"]["path"]
    with pytest.raises(ProofError, match="table Merkle root"):
        verify_proof(bad)
    bad = copy.deepcopy(proof)
    bad["chunks"] = []
    with pytest.raises(ProofError, match="no chunks"):
        verify_proof(bad)
    with pytest.raises(ProofError, match="trusted"):
        verify_proof(proof, trusted_snapshot_hash="00" * 32)
    bad = copy.deepcopy(proof)
    bad["values"]["ghost"] = 1
    with pytest.raises(ProofError, match="not covered"):
        verify_proof(bad)
    bad = copy.deepcopy(proof)
    bad["chunks"] = [c for c in bad["chunks"] if c["stream_name"] != "px"]
    with pytest.raises(ProofError, match="missing chunk"):
        V.decode_values(bad)


def test_null_varchar_and_primitives(db):
    proof = db.prove_row("fills", ["V0", 21])  # 21 % 7 == 0 -> NULL note
    rep = verify_proof(proof)
    assert rep["values"]["note"] is None
    assert rep["values"]["qty"] == 21 and rep["values"]["live"] == 0
    assert json.loads(json.dumps(proof)) == proof
    assert V.symbol_dict_hash(0, []) == V.h(b"\x06", b"\x00\x00\x00\x00")
