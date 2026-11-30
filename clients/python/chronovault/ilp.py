"""Line-protocol formatting and a buffered TCP sender."""

from __future__ import annotations

import math
import socket
from typing import Any, Mapping


def _esc_key(s: str) -> str:
    return s.replace("\\", "\\\\").replace(",", "\\,").replace(" ", "\\ ").replace("=", "\\=")


def _field(v: Any) -> str:
    if isinstance(v, bool):
        return "t" if v else "f"
    if isinstance(v, int):
        return f"{v}i"
    if isinstance(v, float):
        if math.isnan(v) or math.isinf(v):
            raise ValueError("NaN/inf cannot be sent; omit the field to write NULL")
        return repr(v)
    s = str(v).replace("\\", "\\\\").replace('"', '\\"')
    return f'"{s}"'


def format_line(table: str, tags: Mapping[str, str] | None, fields: Mapping[str, Any], ts_ns: int | None = None) -> str:
    """Formats one line: tags become SYMBOL columns; None fields are omitted (NULL)."""
    head = _esc_key(table)
    for k, v in (tags or {}).items():
        if v is not None:
            head += f",{_esc_key(k)}={_esc_key(str(v))}"
    fs = ",".join(f"{_esc_key(k)}={_field(v)}" for k, v in fields.items() if v is not None)
    if not fs:
        raise ValueError("a line needs at least one non-null field")
    return f"{head} {fs}" + (f" {int(ts_ns)}" if ts_ns is not None else "")


class LineSender:
    """Buffers lines and streams them to the line-protocol TCP port.

    >>> with LineSender("localhost", 9009) as s:
    ...     s.row("trades", {"symbol": "AAPL"}, {"price": 189.5, "size": 100}, ts_ns)
    """

    def __init__(self, host: str = "localhost", port: int = 9009, buffer_lines: int = 10_000):
        self.addr = (host, port)
        self.buffer_lines = buffer_lines
        self.buf: list[str] = []
        self.sock: socket.socket | None = None
        self.sent = 0

    def connect(self) -> "LineSender":
        self.sock = socket.create_connection(self.addr, timeout=30)
        return self

    def row(self, table: str, tags: Mapping[str, str] | None, fields: Mapping[str, Any], ts_ns: int | None = None) -> None:
        self.line(format_line(table, tags, fields, ts_ns))

    def line(self, line: str) -> None:
        self.buf.append(line)
        if len(self.buf) >= self.buffer_lines:
            self.flush()

    def flush(self) -> None:
        if not self.buf:
            return
        if self.sock is None:
            self.connect()
        assert self.sock is not None
        self.sock.sendall(("\n".join(self.buf) + "\n").encode("utf-8"))
        self.sent += len(self.buf)
        self.buf.clear()

    def close(self) -> str:
        """Flushes, half-closes and returns any ERR lines the server sent back."""
        self.flush()
        errors = ""
        if self.sock is not None:
            self.sock.shutdown(socket.SHUT_WR)
            chunks = []
            while True:
                b = self.sock.recv(65536)
                if not b:
                    break
                chunks.append(b)
            self.sock.close()
            self.sock = None
            errors = b"".join(chunks).decode("utf-8")
        return errors

    def __enter__(self) -> "LineSender":
        return self

    def __exit__(self, *exc: Any) -> None:
        self.close()
