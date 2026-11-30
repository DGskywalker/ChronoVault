import pytest

from chronovault import ChronoVault, LineSender, QueryError
from chronovault.client import split_statements, sql_literal

BASE = 1_709_251_200_000_000_000


def test_query_execute_and_results(server):
    db = ChronoVault(server["url"])
    assert db.health()
    rs = db.execute("CREATE TABLE px (sym SYMBOL, p DOUBLE, n LONG, note VARCHAR); "
                    "INSERT INTO px VALUES ('A', 1.5, 1, 'x;y', '2024-03-01T00:00:00Z'), ('B', 2.5, 2, NULL, '2024-03-01T00:00:01Z')")
    assert len(rs) == 2 and rs[1].result["rows"] == 2
    r = db.query("SELECT sym, p, n, note FROM px ORDER BY n")
    assert r.names == ["sym", "p", "n", "note"]
    assert r.rows == [["A", 1.5, 1, "x;y"], ["B", 2.5, 2, None]]
    assert r.dicts()[1]["note"] is None
    assert db.query("SELECT count(*) FROM px").scalar() == 2
    with pytest.raises(ValueError):
        db.query("SELECT * FROM px WHERE n > 99").scalar()
    assert "ScanOp" in db.explain("SELECT * FROM px WHERE n > 1") or "Scan" in db.explain("SELECT * FROM px")
    assert db.query("SELECT * FROM px", limit=1).count == 2


def test_errors(server):
    db = ChronoVault(server["url"])
    with pytest.raises(QueryError) as e:
        db.query("SELEC broken")
    assert e.value.status == 400
    with pytest.raises(QueryError):
        db.query("SELECT * FROM no_such_table")
    with pytest.raises(QueryError):
        db.write("garbage-without-fields")
    assert not ChronoVault("http://127.0.0.1:1").health()


def test_arrow_and_pandas(server):
    db = ChronoVault(server["url"])
    db.write([f"arr,sym=S{i % 3} v={i * 0.5},n={i}i {BASE + i}" for i in range(100)])
    t = db.arrow("SELECT valid_ts, sym, v, n FROM arr")
    assert t.num_rows == 100
    assert str(t.schema.field("valid_ts").type) == "timestamp[ns, tz=UTC]"
    df = db.df("SELECT sym, sum(v) AS s FROM arr GROUP BY sym ORDER BY sym")
    assert list(df["sym"]) == ["S0", "S1", "S2"]
    assert abs(df["s"].sum() - sum(i * 0.5 for i in range(100))) < 1e-9


def test_line_sender_and_metrics(server):
    db = ChronoVault(server["url"])
    with LineSender("127.0.0.1", server["ilp"], buffer_lines=500) as s:
        for i in range(1200):
            s.row("ticks", {"sym": f"T{i % 4}"}, {"px": 100 + i / 100, "q": i}, BASE + i * 1000)
    errs_sender = LineSender("127.0.0.1", server["ilp"]).connect()
    errs_sender.line("ticks,sym=T0 px=\"bad\",q=1i")
    errs = errs_sender.close()
    assert errs.startswith("ERR")
    assert db.query("SELECT count(*) FROM ticks").scalar() == 1200
    m = db.metrics()
    assert m["chronovault_ilp_rows_total"] >= 1200
    assert m["chronovault_queries_total"] >= 1


def test_helpers():
    assert split_statements("SELECT 'a;b'; SELECT 2;") == ["SELECT 'a;b'", "SELECT 2"]
    assert sql_literal("it's") == "'it''s'"
    assert sql_literal(None) == "NULL" and sql_literal(True) == "true" and sql_literal(3) == "3"
