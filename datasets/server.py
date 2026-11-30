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


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


@contextmanager
def running_server(data_dir: str | None = None, keep: bool = False, jvm_opts: str = "-Xmx8g"):
    jar = ROOT / "engine" / "target" / "chronovault.jar"
    if not jar.exists():
        raise SystemExit("build the engine first: make build")
    d = data_dir or tempfile.mkdtemp(prefix="cv-")
    http, ilp = free_port(), free_port()
    env = dict(os.environ, CHRONOVAULT_JVM_OPTS=jvm_opts)
    for k in ("CHRONOVAULT_S3_ENDPOINT",):
        env.pop(k, None)
    log = open(Path(d).parent / (Path(d).name + ".server.log"), "w")
    p = subprocess.Popen([str(ROOT / "bin" / "chronovault"), "server", "--data", d, "--http", str(http), "--ilp", str(ilp)],
                         stdout=log, stderr=subprocess.STDOUT, env=env)
    url = f"http://127.0.0.1:{http}"
    for _ in range(300):
        try:
            if requests.get(url + "/health", timeout=0.5).status_code == 200:
                break
        except requests.RequestException:
            time.sleep(0.1)
    else:
        p.kill()
        raise RuntimeError("server did not start")
    try:
        yield {"url": url, "ilp": ilp, "data": d, "pid": p.pid}
    finally:
        p.terminate()
        p.wait(30)
        log.close()
        if not keep and data_dir is None:
            shutil.rmtree(d, ignore_errors=True)
