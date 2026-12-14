#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Lightweight interactive web viewer for ikernel's panel link (port 27042)."""

import argparse
import io
import json
import socket
import struct
import threading
import time
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse

from PIL import Image

FRAME, POWER, TOUCH, KEY = 0x42464449, 0x57504449, 0x43544449, 0x594B4449
POINTER, WHEEL = 0x54504449, 0x52434449  # 'IDPT', 'IDCR': a desktop's mouse and scroll (macOS)
POINTER_ABSOLUTE = 1
PAGE_KEYBOARD = 0x07

HTML_PAGE = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<title>iDroid (Docker)</title>
<meta name="idroid-mode" content="__MODE__">
<style>
  * { box-sizing: border-box; user-select: none; -webkit-user-select: none; }
  body {
    margin: 0; background: #111; color: #eee; font-family: system-ui, -apple-system, sans-serif;
    display: flex; flex-direction: column; align-items: center; justify-content: center;
    min-height: 100vh; gap: 12px;
  }
  #stage {
    position: relative; background: #000; border-radius: 28px; overflow: hidden;
    box-shadow: 0 20px 60px rgba(0,0,0,0.7), 0 0 0 2px #333;
    max-height: 86vh; display: flex; align-items: center; justify-content: center;
  }
  #screen {
    display: block; max-height: 86vh; max-width: 92vw; width: auto; height: auto;
    touch-action: none; cursor: pointer;
  }
  #status {
    position: absolute; inset: 0; display: flex; align-items: center; justify-content: center;
    background: rgba(0,0,0,0.75); font-size: 15px; padding: 24px; text-align: center;
  }
  .bar { display: flex; gap: 8px; flex-wrap: wrap; justify-content: center; }
  button {
    background: #222; color: #eee; border: 1px solid #444; border-radius: 8px;
    padding: 8px 14px; font-size: 13px; cursor: pointer;
  }
  button:hover { background: #333; }
  .meta { font-size: 12px; color: #888; }
  /* macOS is a landscape desktop: a squarer frame, the real pointer, the keyboard. */
  body.mac #stage { border-radius: 10px; }
  body.mac #screen { cursor: default; outline: none; }
  body.mac #stage:focus-within { box-shadow: 0 20px 60px rgba(0,0,0,0.7), 0 0 0 2px #4a8; }
</style>
</head>
<body>
  <div id="stage">
    <img id="screen" src="/stream.mjpg" alt="screen" draggable="false" tabindex="0">
    <div id="status">Booting... waiting for the framebuffer</div>
  </div>
  <div class="bar" id="bar-ios">
    <button onclick="homeSwipe()">Home Swipe</button>
    <button onclick="sendKey('power')">Wake / Power</button>
    <button onclick="sendKey('volup')">Vol +</button>
    <button onclick="sendKey('voldown')">Vol -</button>
    <button onclick="controlCenter()">Control Center</button>
  </div>
  <div class="bar" id="bar-mac" style="display:none">
    <button onclick="sendKey('power')">Wake / Power</button>
    <button onclick="chord([0xE3, 0x2C])">Cmd+Space</button>
    <button onclick="chord([0xE3, 0x2B])">Cmd+Tab</button>
    <button onclick="chord([0xE3, 0xE1, 0x2B])">Cmd+Shift+Tab</button>
    <button onclick="chord([0xE0, 0xE3, 0x08])">Ctrl+Cmd+E</button>
    <button onclick="releaseKeys()">Release keys</button>
    <button onclick="document.getElementById('stage').requestFullscreen()">Fullscreen</button>
  </div>
  <div class="meta" id="meta">Connecting...</div>
<script>
const img = document.getElementById('screen');
const statusEl = document.getElementById('status');
const metaEl = document.getElementById('meta');

let down = false;
const sendQueue = [];
let flushing = false;

function coords(e) {
  const r = img.getBoundingClientRect();
  return [
    Math.min(1, Math.max(0, (e.clientX - r.left) / r.width)),
    Math.min(1, Math.max(0, (e.clientY - r.top) / r.height)),
  ];
}

async function flushQueue() {
  if (flushing) return;
  flushing = true;
  try {
    while (sendQueue.length > 0) {
      const item = sendQueue.shift();
      try {
        await fetch(item.path, {
          method: 'POST',
          headers: {'Content-Type': 'application/json'},
          body: JSON.stringify(item.body),
        });
      } catch (_) {}
    }
  } finally {
    flushing = false;
  }
}

function post(path, body) {
  // Coalesce consecutive move events already queued while keeping down/up/cancel strictly ordered.
  if (
    path === '/api/touch' &&
    body.phase === 1 &&
    sendQueue.length > 0 &&
    sendQueue[sendQueue.length - 1].path === '/api/touch' &&
    sendQueue[sendQueue.length - 1].body.phase === 1
  ) {
    sendQueue[sendQueue.length - 1].body = body;
  } else if (
    path === '/api/pointer' &&
    sendQueue.length > 0 &&
    sendQueue[sendQueue.length - 1].path === '/api/pointer' &&
    sendQueue[sendQueue.length - 1].body.buttons === body.buttons
  ) {
    sendQueue[sendQueue.length - 1].body = body;  // same buttons: only the position moved
  } else {
    sendQueue.push({path, body});
  }
  flushQueue();
}

const MODE = document.querySelector('meta[name=idroid-mode]').content;
document.body.classList.add(MODE);
document.getElementById(MODE === 'mac' ? 'bar-ios' : 'bar-mac').style.display = 'none';
document.getElementById(MODE === 'mac' ? 'bar-mac' : 'bar-ios').style.display = '';
const OS = MODE === 'mac' ? 'macOS' : 'iOS';
img.alt = OS + ' screen';

if (MODE !== 'mac') {
img.addEventListener('pointerdown', (e) => {
  e.preventDefault();
  img.setPointerCapture(e.pointerId);
  down = true;
  const [x, y] = coords(e);
  post('/api/touch', {phase: 0, x, y});
});
img.addEventListener('pointermove', (e) => {
  if (!down) return;
  const [x, y] = coords(e);
  post('/api/touch', {phase: 1, x, y});
});
function endPointer(e) {
  if (!down) return;
  down = false;
  const [x, y] = coords(e);
  post('/api/touch', {phase: 2, x, y});
}
img.addEventListener('pointerup', endPointer);
img.addEventListener('pointercancel', endPointer);
}

// ---- macOS: pointer, scroll and keyboard (the panel link's IDPT, IDCR and IDKY packets) ----
// KeyboardEvent.code -> USB HID keyboard usage (page 0x07). Cmd is the browser's Meta key.
const HID = {
  Enter: 0x28, Escape: 0x29, Backspace: 0x2A, Tab: 0x2B, Space: 0x2C, Minus: 0x2D, Equal: 0x2E,
  BracketLeft: 0x2F, BracketRight: 0x30, Backslash: 0x31, Semicolon: 0x33, Quote: 0x34,
  Backquote: 0x35, Comma: 0x36, Period: 0x37, Slash: 0x38, CapsLock: 0x39, PrintScreen: 0x46,
  ScrollLock: 0x47, Pause: 0x48, Insert: 0x49, Home: 0x4A, PageUp: 0x4B, Delete: 0x4C, End: 0x4D,
  PageDown: 0x4E, ArrowRight: 0x4F, ArrowLeft: 0x50, ArrowDown: 0x51, ArrowUp: 0x52,
  IntlBackslash: 0x64, ControlLeft: 0xE0, ShiftLeft: 0xE1, AltLeft: 0xE2, MetaLeft: 0xE3,
  ControlRight: 0xE4, ShiftRight: 0xE5, AltRight: 0xE6, MetaRight: 0xE7,
};
for (let i = 0; i < 26; i++) HID['Key' + String.fromCharCode(65 + i)] = 0x04 + i;
for (let i = 1; i <= 9; i++) HID['Digit' + i] = 0x1E + i - 1;
HID.Digit0 = 0x27;
for (let i = 1; i <= 12; i++) HID['F' + i] = 0x3A + i - 1;

const heldKeys = new Set();
function hid(usage, down) {
  if (down) heldKeys.add(usage); else heldKeys.delete(usage);
  post('/api/hid', {usage, down: down ? 1 : 0});
}
function releaseKeys() { for (const u of [...heldKeys]) hid(u, false); }
function chord(usages) {
  usages.forEach((u) => hid(u, true));
  setTimeout(() => usages.slice().reverse().forEach((u) => hid(u, false)), 80);
}

function pointer(e, buttons) {
  const [x, y] = coords(e);
  post('/api/pointer', {buttons, x, y});
}

if (MODE === 'mac') {
  img.addEventListener('contextmenu', (e) => e.preventDefault());
  img.addEventListener('pointerdown', (e) => {
    e.preventDefault();
    img.focus();
    img.setPointerCapture(e.pointerId);
    pointer(e, e.buttons || 1);  // a finger reports no button: it is the primary one
  });
  img.addEventListener('pointermove', (e) => pointer(e, e.pointerType === 'touch' ? 1 : e.buttons));
  const up = (e) => pointer(e, 0);
  img.addEventListener('pointerup', up);
  img.addEventListener('pointercancel', up);
  img.addEventListener('wheel', (e) => {
    e.preventDefault();
    // A notch is ~100 px in a browser; the app sends 3 units per notch.
    const k = e.deltaMode === 1 ? 1 : e.deltaMode === 2 ? 10 : 1 / 100;
    post('/api/wheel', {dy: -e.deltaY * k * 3, dx: -e.deltaX * k * 3});
  }, {passive: false});
  img.addEventListener('keydown', (e) => {
    const u = HID[e.code];
    if (u === undefined) return;
    e.preventDefault();
    if (!e.repeat) hid(u, true);
  });
  img.addEventListener('keyup', (e) => {
    const u = HID[e.code];
    if (u === undefined) return;
    e.preventDefault();
    hid(u, false);
  });
  // A key left down when focus goes would repeat in the guest for good.
  img.addEventListener('blur', releaseKeys);
}

function sendKey(name) { post('/api/key', {name}); }
function homeSwipe() { post('/api/swipe', {x0: 0.5, y0: 0.995, x1: 0.5, y1: 0.4, duration: 0.25}); }
function controlCenter() { post('/api/swipe', {x0: 0.85, y0: 0.0, x1: 0.85, y1: 0.45, duration: 0.25}); }

async function pollStatus() {
  try {
    const r = await fetch('/api/status');
    const s = await r.json();
    if (s.frames > 0) {
      statusEl.style.display = 'none';
      metaEl.textContent = `Connected | ${s.width}x${s.height} | frame #${s.frames} | panel ${s.power ? 'on' : 'off'}` +
        (MODE === 'mac' ? ' | click the screen to type' : '');
    } else {
      statusEl.style.display = 'flex';
      statusEl.textContent = s.connected
        ? `Connected to panel link; waiting for first ${OS} frame...`
        : `Booting ${OS}... waiting for the panel link (port 27042)`;
      metaEl.textContent = s.connected ? 'Waiting for first frame...' : 'Waiting for the panel link...';
    }
  } catch (e) {}
  setTimeout(pollStatus, 1000);
}
pollStatus();
</script>
</body>
</html>
"""

KEY_CODES = {
    "power": (0x0C, 0x30),
    "volup": (0x0C, 0xE9),
    "voldown": (0x0C, 0xEA),
    "home": (0x0C, 0x40),
}


def recv_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(min(1 << 20, n - len(buf)))
        if not chunk:
            raise EOFError("panel link closed")
        buf += chunk
    return bytes(buf)


class PanelBridge:
    def __init__(self, host: str, port: int, mode: str = "ios"):
        self.host = host
        self.port = port
        self.mode = mode
        # Frames are scaled down to keep the MJPEG stream responsive: a phone's to 720 wide,
        # a desktop's (landscape, small text) to 1280.
        self.max_width = 1280 if mode == "mac" else 720
        self.lock = threading.Lock()
        self.cond = threading.Condition(self.lock)
        self.sock: socket.socket | None = None
        self.send_lock = threading.Lock()
        self.input_lock = threading.Lock()
        self.connected = False
        self.power = True
        self.width = 0
        self.height = 0
        self.frames = 0
        self.jpeg: bytes | None = None

    def start(self) -> None:
        t = threading.Thread(target=self._loop, daemon=True)
        t.start()

    def _loop(self) -> None:
        while True:
            s = None
            try:
                s = socket.create_connection((self.host, self.port), timeout=5.0)
                s.settimeout(None)
                with self.lock:
                    self.sock = s
                    self.connected = True
                while True:
                    magic, a, b, c = struct.unpack("<4I", recv_exact(s, 16))
                    if magic == FRAME:
                        rgba = recv_exact(s, a * b * 4)
                        img = Image.frombytes("RGBA", (a, b), rgba).convert("RGB")
                        # Scale down slightly if huge to keep MJPEG responsive
                        if a > self.max_width:
                            nh = int(b * self.max_width / a)
                            img = img.resize((self.max_width, nh), Image.Resampling.BILINEAR)
                        out = io.BytesIO()
                        img.save(out, format="JPEG", quality=82)
                        jpg = out.getvalue()
                        with self.cond:
                            self.width = a
                            self.height = b
                            self.frames += 1
                            self.jpeg = jpg
                            self.cond.notify_all()
                    elif magic == POWER:
                        with self.lock:
                            self.power = bool(a)
            except Exception:
                with self.lock:
                    self.connected = False
                    self.sock = None
                if s is not None:
                    try:
                        s.close()
                    except Exception:
                        pass
                time.sleep(1.0)

    def send_raw(self, data: bytes) -> bool:
        with self.lock:
            s = self.sock
        if s is None:
            return False
        try:
            with self.send_lock:
                s.sendall(data)
            return True
        except Exception:
            return False

    def _send_touch(self, phase: int, x: float, y: float, finger: int = 1) -> bool:
        return self.send_raw(struct.pack("<IIIff", TOUCH, finger, phase, float(x), float(y)))

    def touch(self, phase: int, x: float, y: float, finger: int = 1) -> bool:
        with self.input_lock:
            return self._send_touch(phase, x, y, finger)

    def pointer(self, buttons: int, x: float, y: float) -> bool:
        """A desktop mouse: absolute position (0..1 of the panel) and the buttons held
        (1 primary, 2 secondary, 4 middle), as the app's PanelLink.pointer sends it."""
        buttons = int(buttons) & 7
        x = min(1.0, max(0.0, float(x)))
        y = min(1.0, max(0.0, float(y)))
        with self.input_lock:
            return self.send_raw(struct.pack("<IIIff", POINTER, buttons, POINTER_ABSOLUTE, x, y))

    def wheel(self, dy: float, dx: float) -> bool:
        dy = max(-64.0, min(64.0, float(dy)))
        dx = max(-64.0, min(64.0, float(dx)))
        with self.input_lock:
            return self.send_raw(struct.pack("<IffII", WHEEL, dy, dx, 0, 0))

    def hid_key(self, usage: int, down: bool) -> bool:
        """A keyboard-page (0x07) usage going down or up; the browser sends the key repeat's
        timing itself, so only transitions come here."""
        usage = int(usage)
        if not 0x04 <= usage <= 0xE7:
            return False
        with self.input_lock:
            return self.send_raw(struct.pack("<IIIII", KEY, PAGE_KEYBOARD, usage, 1 if down else 0, 0))

    def key(self, name: str) -> bool:
        if name not in KEY_CODES:
            return False
        page, usage = KEY_CODES[name]
        with self.input_lock:
            ok = self.send_raw(struct.pack("<IIIII", KEY, page, usage, 1, 0))
            if not ok:
                return False
            time.sleep(0.06)
            return self.send_raw(struct.pack("<IIIII", KEY, page, usage, 0, 0))

    def swipe(self, x0: float, y0: float, x1: float, y1: float, duration: float = 0.25) -> None:
        duration = max(0.02, min(float(duration), 5.0))
        steps = max(2, int(duration * 60))
        with self.input_lock:
            if not self._send_touch(0, x0, y0):
                return
            for i in range(1, steps + 1):
                t = i / steps
                time.sleep(duration / steps)
                self._send_touch(1, x0 + (x1 - x0) * t, y0 + (y1 - y0) * t)
            self._send_touch(2, x1, y1)


def _host_matches(url_header: str, host_header: str) -> bool:
    parsed = urlparse(url_header)
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        return False
    return parsed.netloc.lower() == host_header.strip().lower()


def make_handler(bridge: PanelBridge):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            pass

        def _same_origin_ok(self) -> bool:
            host = self.headers.get("Host", "").strip()
            if not host:
                return False
            sec_fetch_site = self.headers.get("Sec-Fetch-Site")
            if sec_fetch_site is not None and sec_fetch_site.strip().lower() != "same-origin":
                return False
            origin = self.headers.get("Origin")
            if origin is not None:
                if origin.strip().lower() == "null" or not _host_matches(origin, host):
                    return False
            else:
                referer = self.headers.get("Referer")
                if referer is not None and not _host_matches(referer, host):
                    return False
            ctype = self.headers.get("Content-Type", "").split(";", 1)[0].strip().lower()
            if ctype != "application/json":
                return False
            return True

        def do_GET(self):
            if self.path in ("/", "/index.html"):
                body = HTML_PAGE.replace("__MODE__", bridge.mode).encode("utf-8")
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            elif self.path == "/api/status":
                with bridge.lock:
                    payload = json.dumps(
                        {
                            "connected": bridge.connected,
                            "power": bridge.power,
                            "width": bridge.width,
                            "height": bridge.height,
                            "frames": bridge.frames,
                            "mode": bridge.mode,
                        }
                    ).encode("utf-8")
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
            elif self.path == "/frame.jpg":
                with bridge.lock:
                    jpg = bridge.jpeg
                if not jpg:
                    self.send_error(HTTPStatus.SERVICE_UNAVAILABLE, "no frame yet")
                    return
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "image/jpeg")
                self.send_header("Content-Length", str(len(jpg)))
                self.end_headers()
                self.wfile.write(jpg)
            elif self.path == "/stream.mjpg":
                self.close_connection = True
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
                self.send_header("Cache-Control", "no-store")
                self.send_header("Connection", "close")
                self.end_headers()
                last_seq = -1
                try:
                    while True:
                        with bridge.cond:
                            while bridge.frames == last_seq or bridge.jpeg is None:
                                bridge.cond.wait(timeout=2.0)
                            jpg = bridge.jpeg
                            last_seq = bridge.frames
                        self.wfile.write(
                            b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                            + str(len(jpg)).encode()
                            + b"\r\n\r\n"
                            + jpg
                            + b"\r\n"
                        )
                        self.wfile.flush()
                except Exception:
                    pass
            else:
                self.send_error(HTTPStatus.NOT_FOUND)

        def do_POST(self):
            if not self._same_origin_ok():
                self.send_error(HTTPStatus.FORBIDDEN, "cross-origin or non-JSON control request rejected")
                return
            n = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(n) if n > 0 else b"{}"
            try:
                data = json.loads(raw.decode("utf-8"))
            except Exception:
                self.send_error(HTTPStatus.BAD_REQUEST)
                return
            if self.path == "/api/touch":
                bridge.touch(int(data.get("phase", 0)), float(data.get("x", 0.5)), float(data.get("y", 0.5)))
            elif self.path == "/api/key":
                bridge.key(str(data.get("name", "")))
            elif self.path == "/api/pointer":
                bridge.pointer(int(data.get("buttons", 0)), float(data.get("x", 0.5)), float(data.get("y", 0.5)))
            elif self.path == "/api/wheel":
                bridge.wheel(float(data.get("dy", 0.0)), float(data.get("dx", 0.0)))
            elif self.path == "/api/hid":
                bridge.hid_key(int(data.get("usage", 0)), bool(int(data.get("down", 0))))
            elif self.path == "/api/swipe":
                bridge.swipe(
                    float(data.get("x0", 0.5)),
                    float(data.get("y0", 0.99)),
                    float(data.get("x1", 0.5)),
                    float(data.get("y1", 0.4)),
                    float(data.get("duration", 0.25)),
                )
            else:
                self.send_error(HTTPStatus.NOT_FOUND)
                return
            self.send_response(HTTPStatus.NO_CONTENT)
            self.send_header("Content-Length", "0")
            self.end_headers()

    return Handler


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--panel-host", default="127.0.0.1")
    ap.add_argument("--panel-port", type=int, default=27042)
    ap.add_argument("--listen-host", default="0.0.0.0")
    ap.add_argument("--listen-port", type=int, default=8080)
    ap.add_argument(
        "--mode",
        choices=("ios", "mac"),
        default="ios",
        help="ios: a phone (touch, home swipe, volume keys); mac: a landscape desktop (mouse, keyboard, scroll)",
    )
    args = ap.parse_args()

    bridge = PanelBridge(args.panel_host, args.panel_port, args.mode)
    bridge.start()
    srv = ThreadingHTTPServer((args.listen_host, args.listen_port), make_handler(bridge))
    print(f"[web-panel] listening on http://{args.listen_host}:{args.listen_port} ({args.mode})", flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
