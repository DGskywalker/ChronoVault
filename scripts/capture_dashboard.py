"""Full-page screenshots of the built dashboard (dashboard/out) with a local headless Chromium browser.

Drives the browser over the DevTools protocol with a minimal standard-library WebSocket client, so no extra
Python packages are needed.

Writes output/dashboard/<theme>/<page>.png, output/dashboard/thumbs/<page>.png and output/dashboard/tour.gif. Uses a throwaway browser profile.
Set CHROME=/path/to/chromium-binary to choose the browser; otherwise common macOS/Linux locations are tried.
"""

from __future__ import annotations

import base64
import functools
import http.server
import json
import os
import shutil
import socket
import struct
import subprocess
import tempfile
import threading
import time
import urllib.request
from pathlib import Path

from PIL import Image, ImageChops

ROOT = Path(__file__).resolve().parents[1]
SITE = ROOT / "dashboard" / "out"
OUT = ROOT / "output" / "dashboard"
PAGES = [("01-overview", "/"), ("02-end-to-end", "/benchmarks/"), ("03-micro-benchmarks", "/jmh/"),
         ("04-data-quality", "/quality/"), ("05-bitemporal", "/bitemporal/"), ("06-correctness", "/integrity/"),
         ("07-methodology", "/methodology/")]
CANDIDATES = [
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
    "/Applications/Chromium.app/Contents/MacOS/Chromium",
    "/Applications/Brave Browser.app/Contents/MacOS/Brave Browser",
    "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
    "google-chrome", "chromium", "chromium-browser",
]


def browser() -> str:
    for c in [os.environ.get("CHROME")] + CANDIDATES:
        if c and (Path(c).exists() or shutil.which(c)):
            return c
    raise SystemExit("no Chromium-based browser found; set CHROME=/path/to/chrome")


class Cdp:
    """Just enough of RFC 6455 to talk to the DevTools protocol over a local socket."""

    def __init__(self, ws_url: str):
        host, rest = ws_url.removeprefix("ws://").split("/", 1)
        h, port = host.split(":")
        self.sock = socket.create_connection((h, int(port)), timeout=60)
        key = base64.b64encode(os.urandom(16)).decode()
        self.sock.sendall((f"GET /{rest} HTTP/1.1\r\nHost: {host}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                           f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n").encode())
        buf = b""
        while b"\r\n\r\n" not in buf:
            buf += self.sock.recv(4096)
        if b" 101 " not in buf.split(b"\r\n", 1)[0]:
            raise RuntimeError("websocket handshake failed: " + buf.decode(errors="replace"))
        self.rest = buf.split(b"\r\n\r\n", 1)[1]
        self.next_id = 0
        self.events: list[dict] = []

    def _read(self, n: int) -> bytes:
        while len(self.rest) < n:
            chunk = self.sock.recv(1 << 20)
            if not chunk:
                raise ConnectionError("devtools socket closed")
            self.rest += chunk
        out, self.rest = self.rest[:n], self.rest[n:]
        return out

    def _recv(self) -> dict:
        data = b""
        while True:
            b0, b1 = self._read(2)
            n = b1 & 0x7F
            if n == 126:
                n = struct.unpack(">H", self._read(2))[0]
            elif n == 127:
                n = struct.unpack(">Q", self._read(8))[0]
            data += self._read(n)
            if b0 & 0x80:
                return json.loads(data)

    def send(self, method: str, **params) -> dict:
        self.next_id += 1
        payload = json.dumps({"id": self.next_id, "method": method, "params": params}).encode()
        mask = os.urandom(4)
        n = len(payload)
        head = bytes([0x81]) + (bytes([0x80 | n]) if n < 126 else bytes([0x80 | 126]) + struct.pack(">H", n)
                                 if n < 65536 else bytes([0x80 | 127]) + struct.pack(">Q", n))
        self.sock.sendall(head + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(payload)))
        while True:
            msg = self._recv()
            if msg.get("id") == self.next_id:
                if "error" in msg:
                    raise RuntimeError(f"{method}: {msg['error']}")
                return msg.get("result", {})
            self.events.append(msg)

    def wait_event(self, method: str, timeout: float = 30) -> None:
        end = time.time() + timeout
        while time.time() < end:
            if any(e.get("method") == method for e in self.events):
                self.events.clear()
                return
            self.events.append(self._recv())
        raise TimeoutError(method)


def launch(chrome: str, profile: str) -> tuple[subprocess.Popen, Cdp]:
    proc = subprocess.Popen([chrome, "--headless=new", "--disable-gpu", "--hide-scrollbars", "--no-first-run",
                             "--no-default-browser-check", "--remote-debugging-port=0", f"--user-data-dir={profile}",
                             "about:blank"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    port_file = Path(profile) / "DevToolsActivePort"
    for _ in range(300):
        if port_file.exists() and port_file.read_text().strip():
            break
        time.sleep(0.1)
    else:
        proc.kill()
        raise RuntimeError("browser did not open a DevTools port")
    port = int(port_file.read_text().split()[0])
    pages = json.load(urllib.request.urlopen(f"http://127.0.0.1:{port}/json/list"))
    page = next(p for p in pages if p.get("type") == "page")
    return proc, Cdp(page["webSocketDebuggerUrl"])


def capture(cdp: Cdp, url: str, theme: str, png: Path) -> None:
    cdp.send("Emulation.setDeviceMetricsOverride", width=1280, height=900, deviceScaleFactor=2, mobile=False)
    cdp.send("Emulation.setEmulatedMedia", features=[{"name": "prefers-color-scheme", "value": theme}])
    cdp.send("Page.navigate", url=url)
    cdp.wait_event("Page.loadEventFired")
    time.sleep(0.6)  # let client components hydrate
    h = cdp.send("Runtime.evaluate", expression="document.documentElement.scrollHeight", returnByValue=True)["result"]["value"]
    shot = cdp.send("Page.captureScreenshot", format="png", captureBeyondViewport=True,
                    clip={"x": 0, "y": 0, "width": 1280, "height": h, "scale": 1})
    png.write_bytes(base64.b64decode(shot["data"]))


def trim_bottom(path: Path, pad: int = 48) -> None:
    """Crops the empty page background below the content (the window is taller than any page)."""
    im = Image.open(path).convert("RGB")
    bg = Image.new("RGB", im.size, im.getpixel((2, im.height - 2)))
    box = ImageChops.difference(im, bg).getbbox()
    if box:
        im.crop((0, 0, im.width, min(im.height, box[3] + pad))).save(path, optimize=True)


def make_thumbs() -> None:
    """Uniform 16:10 thumbnails (top of each light page) for galleries; the full captures stay alongside."""
    d = OUT / "thumbs"
    d.mkdir(parents=True, exist_ok=True)
    for name, _ in PAGES:
        im = Image.open(OUT / "light" / f"{name}.png").convert("RGB")
        top = im.crop((0, 0, im.width, min(im.height, im.width * 10 // 16)))
        canvas = Image.new("RGB", (im.width, im.width * 10 // 16), im.getpixel((2, 2)))
        canvas.paste(top, (0, 0))
        canvas.resize((1280, 800), Image.LANCZOS).save(d / f"{name}.png", optimize=True)


def main() -> None:
    if not (SITE / "index.html").exists():
        raise SystemExit("build the dashboard first: make dashboard")
    chrome = browser()
    class Quiet(http.server.SimpleHTTPRequestHandler):
        def log_message(self, *a):
            pass

    handler = functools.partial(Quiet, directory=str(SITE))
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{srv.server_address[1]}"
    profile = tempfile.mkdtemp(prefix="cv-shot-")
    proc, cdp = launch(chrome, profile)
    try:
        cdp.send("Page.enable")
        for theme in ("light", "dark"):
            d = OUT / theme
            d.mkdir(parents=True, exist_ok=True)
            for name, path in PAGES:
                png = d / f"{name}.png"
                capture(cdp, base + path, theme, png)
                trim_bottom(png)
                print(png.relative_to(ROOT))
        # tour: the top 1500 px (at 2x) of each light page, scaled to 960 wide, on one fixed-size canvas
        frames = []
        for name, _ in PAGES:
            im = Image.open(OUT / "light" / f"{name}.png").convert("RGB")
            im = im.crop((0, 0, im.width, min(im.height, 1500)))
            im = im.resize((960, im.height * 960 // im.width), Image.LANCZOS)
            canvas = Image.new("RGB", (960, 1500 * 960 // 2560), im.getpixel((2, 2)))
            canvas.paste(im, (0, 0))
            frames.append(canvas.quantize(colors=160, method=Image.Quantize.MEDIANCUT))
        frames[0].save(OUT / "tour.gif", save_all=True, append_images=frames[1:], duration=2400, loop=0, optimize=True)
        print((OUT / "tour.gif").relative_to(ROOT))
        make_thumbs()
    finally:
        proc.terminate()
        proc.wait(15)
        srv.shutdown()
        shutil.rmtree(profile, ignore_errors=True)


if __name__ == "__main__":
    main()
