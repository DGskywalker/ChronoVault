import json

from chronovault.cli import main


def test_cli_roundtrip(server, tmp_path, capsys):
    u = ["--url", server["url"]]
    lp = tmp_path / "x.lp"
    lp.write_text("cli_t,k=a v=1.0 1000\ncli_t,k=b v=2.0 2000\n")
    assert main(u + ["write", str(lp)]) == 0
    assert main(u + ["query", "SELECT count(*) FROM cli_t"]) == 0
    capsys.readouterr()
    assert main(u + ["query", "SELECT count(*) FROM cli_t"]) == 0
    assert json.loads(capsys.readouterr().out)["rows"] == [[2]]
    assert main(u + ["query", "CREATE TABLE cli_k (id LONG, v DOUBLE) KEY(id)"]) == 0
    assert main(u + ["query", "INSERT INTO cli_k VALUES (7, 3.5, '2024-03-01T00:00:00Z')"]) == 0
    pf = tmp_path / "p.json"
    assert main(u + ["prove", "cli_k", "7", "-o", str(pf)]) == 0
    capsys.readouterr()
    assert main(["verify-proof", str(pf)]) == 0
    assert json.loads(capsys.readouterr().out)["status"] == "PASS"
    assert main(["verify-proof", str(pf), "--trusted-hash", "ab" * 32]) == 1
    assert main(u + ["prove", "cli_k", "7"]) == 0
    assert main(u + ["query", "SELEC nope"]) == 1
    assert main(u + ["health"]) == 0
    assert main(["--url", "http://127.0.0.1:1", "health"]) == 1
