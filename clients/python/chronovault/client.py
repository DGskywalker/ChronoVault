"""HTTP client for the ChronoVault server."""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Iterable

import requests


class QueryError(RuntimeError):
    """Raised when the server rejects a statement."""

    def __init__(self, status: int, message: str):
        super().__init__(f"HTTP {status}: {message}")
        self.status = status
        self.message = message


@dataclass
class Result:
    columns: list[dict[str, str]] = field(default_factory=list)
    rows: list[list[Any]] = field(default_factory=list)
    count: int = 0
    result: Any = None
    message: str | None = None
    plan: str | None = None
    elapsed_ms: float = 0.0

    @property
    def names(self) -> list[str]:
        return [c["name"] for c in self.columns]

    def dicts(self) -> list[dict[str, Any]]:
        n = self.names
        return [dict(zip(n, r)) for r in self.rows]

    def scalar(self) -> Any:
        if not self.rows or not self.rows[0]:
            raise ValueError("result has no rows")
        return self.rows[0][0]


class ChronoVault:
    """Thin client for `/query`, `/write`, `/metrics` and `/health`.

    >>> db = ChronoVault("http://localhost:9000")
    >>> db.query("SELECT count(*) FROM trades").scalar()
    """

    def __init__(self, url: str = "http://localhost:9000", timeout: float = 60.0, session: requests.Session | None = None):
        self.url = url.rstrip("/")
        self.timeout = timeout
        self.http = session or requests.Session()

    # -- queries ---------------------------------------------------------------------------------
    def _post_query(self, sql: str, **params: Any) -> requests.Response:
        r = self.http.post(f"{self.url}/query", params={k: v for k, v in params.items() if v is not None},
                           data=sql.encode("utf-8"), headers={"Content-Type": "text/plain"}, timeout=self.timeout)
        if r.status_code != 200:
            try:
                msg = r.json().get("error", r.text)
            except ValueError:
                msg = r.text
            raise QueryError(r.status_code, msg)
        return r

    def query(self, sql: str, limit: int | None = None, timeout_ms: int | None = None) -> Result:
        j = self._post_query(sql, limit=limit, timeout_ms=timeout_ms).json()
        return Result(columns=j.get("columns", []), rows=j.get("dataset", []), count=j.get("count", 0),
                      result=j.get("result"), message=j.get("message"), plan=j.get("plan"), elapsed_ms=j.get("elapsed_ms", 0.0))

    def execute(self, script: str) -> list[Result]:
        """Runs several ';'-separated statements (quotes respected)."""
        return [self.query(s) for s in split_statements(script)]

    def arrow(self, sql: str):
        """Returns a `pyarrow.Table` decoded from the Arrow IPC stream endpoint."""
        import pyarrow as pa

        r = self._post_query(sql, fmt="arrow")
        return pa.ipc.open_stream(r.content).read_all()

    def df(self, sql: str):
        """Returns a pandas DataFrame (via Arrow, so timestamps keep nanosecond precision)."""
        return self.arrow(sql).to_pandas()

    def explain(self, sql: str) -> str:
        return self.query("EXPLAIN " + sql).plan or ""

    # -- bitemporal / integrity helpers ------------------------------------------------------------
    def snapshot(self, name: str) -> dict[str, Any]:
        return self.query(f"CREATE SNAPSHOT {name}").result

    def verify_snapshot(self, hash_or_name: str) -> dict[str, Any]:
        return self.query(f"VERIFY SNAPSHOT '{hash_or_name}'").result

    def prove_row(self, table: str, key: Iterable[Any], as_of: int | None = None) -> dict[str, Any]:
        k = ", ".join(sql_literal(v) for v in key)
        tail = f" AS OF KNOWLEDGE {as_of}" if as_of is not None else ""
        return self.query(f"PROVE ROW {table} ({k}){tail}").result

    # -- ingest / ops ----------------------------------------------------------------------------------
    def write(self, lines: str | Iterable[str]) -> dict[str, Any]:
        body = lines if isinstance(lines, str) else "\n".join(lines)
        r = self.http.post(f"{self.url}/write", data=body.encode("utf-8"), timeout=self.timeout)
        j = r.json()
        if r.status_code != 200:
            raise QueryError(r.status_code, "; ".join(j.get("messages", [])) or j.get("error", ""))
        return j

    def metrics(self) -> dict[str, float]:
        out: dict[str, float] = {}
        for line in self.http.get(f"{self.url}/metrics", timeout=self.timeout).text.splitlines():
            if line and not line.startswith("#"):
                k, v = line.rsplit(" ", 1)
                out[k] = float(v)
        return out

    def health(self) -> bool:
        try:
            return self.http.get(f"{self.url}/health", timeout=5).status_code == 200
        except requests.RequestException:
            return False


def sql_literal(v: Any) -> str:
    if v is None:
        return "NULL"
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, (int, float)):
        return repr(v)
    return "'" + str(v).replace("'", "''") + "'"


def split_statements(text: str) -> list[str]:
    out, cur, q = [], [], False
    for ch in text:
        if ch == "'":
            q = not q
        if ch == ";" and not q:
            s = "".join(cur).strip()
            if s:
                out.append(s)
            cur = []
        else:
            cur.append(ch)
    s = "".join(cur).strip()
    if s:
        out.append(s)
    return out
