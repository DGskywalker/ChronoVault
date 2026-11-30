import os
import socket
import subprocess
import tempfile
import time
from pathlib import Path

import pytest
import requests

ROOT = Path(__file__).resolve().parents[3]


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


@pytest.fixture(scope="session")
def server():
    jar = ROOT / "engine" / "target" / "chronovault.jar"
    if not jar.exists():
        pytest.skip("build the engine first: mvn -pl engine package")
    http, ilp = free_port(), free_port()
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
