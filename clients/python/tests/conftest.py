import os
import socket
import subprocess
import tempfile
import time
from pathlib import Path

import pytest
import requests

ROOT = Path(__file__).resolve().parents[3]


def free_ports(n: int) -> list[int]:
    """Distinct free ports: every socket stays open until all are chosen, so the OS cannot hand one out twice."""
    socks = [socket.socket() for _ in range(n)]
    try:
        for s in socks:
            s.bind(("", 0))
        return [s.getsockname()[1] for s in socks]
    finally:
        for s in socks:
            s.close()


@pytest.fixture(scope="session")
def server():
    jar = ROOT / "engine" / "target" / "chronovault.jar"
    if not jar.exists():
        pytest.skip("build the engine first: mvn -pl engine package")
    http, ilp = free_ports(2)
    data = tempfile.mkdtemp(prefix="cv-py-")
    env = dict(os.environ)
    for k in ("CHRONOVAULT_S3_ENDPOINT", "AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"):
        env.pop(k, None)
    proc = subprocess.Popen([str(ROOT / "bin" / "chronovault"), "server", "--data", data, "--http", str(http), "--ilp", str(ilp)],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, env=env)
    url = f"http://127.0.0.1:{http}"
    for _ in range(200):
        try:
            if requests.get(url + "/health", timeout=0.5).status_code == 200:
                break
        except requests.RequestException:
            time.sleep(0.1)
    else:
        proc.kill()
        raise RuntimeError("server did not start: " + proc.stdout.read().decode())
    yield {"url": url, "ilp": ilp, "data": data}
    proc.terminate()
    proc.wait(10)
