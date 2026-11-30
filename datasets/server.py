"""Starts a throwaway ChronoVault server from the built jar (used by dataset and benchmark scripts)."""

from __future__ import annotations

import os
import shutil
import socket
import subprocess
import tempfile
import time
from contextlib import contextmanager
from pathlib import Path

import requests

ROOT = Path(__file__).resolve().parents[1]


def free_ports(n: int = 2) -> list[int]:
    """n distinct free ports; all sockets stay open until every port is chosen, so none repeats."""
    socks = [socket.socket() for _ in range(n)]
    try:
        for s in socks:
            s.bind(("", 0))
        return [s.getsockname()[1] for s in socks]
    finally:
        for s in socks:
            s.close()


def free_port() -> int:
    return free_ports(1)[0]


@contextmanager
def running_server(data_dir: str | None = None, keep: bool = False, jvm_opts: str = "-Xmx8g"):
    jar = ROOT / "engine" / "target" / "chronovault.jar"
    if not jar.exists():
        raise SystemExit("build the engine first: make build")
    d = data_dir or tempfile.mkdtemp(prefix="cv-")
    env = dict(os.environ, CHRONOVAULT_JVM_OPTS=jvm_opts)
    for k in ("CHRONOVAULT_S3_ENDPOINT",):
        env.pop(k, None)
    log_path = Path(d).parent / (Path(d).name + ".server.log")
    for _attempt in range(3):  # a chosen port can still be taken by another process before the JVM binds it
        http, ilp = free_ports(2)
        log = open(log_path, "w")
        p = subprocess.Popen([str(ROOT / "bin" / "chronovault"), "server", "--data", d, "--http", str(http), "--ilp", str(ilp)],
                             stdout=log, stderr=subprocess.STDOUT, env=env)
        url = f"http://127.0.0.1:{http}"
        up = False
        for _ in range(300):
            if p.poll() is not None:
                break
            try:
                if requests.get(url + "/health", timeout=0.5).status_code == 200:
                    up = True
                    break
            except requests.RequestException:
                pass
            time.sleep(0.1)
        if up:
            break
        p.kill()
        p.wait(10)
        log.close()
        if "BindException" not in log_path.read_text():
            raise RuntimeError(f"server did not start; see {log_path}")
    else:
        raise RuntimeError(f"server did not start after 3 attempts; see {log_path}")
    try:
        yield {"url": url, "ilp": ilp, "data": d, "pid": p.pid}
    finally:
        p.terminate()
        p.wait(30)
        log.close()
        if not keep and data_dir is None:
            shutil.rmtree(d, ignore_errors=True)
