#!/usr/bin/env python3
"""Test-only deterministic fixture server for large-workload simulations.

Serves /f<N>.mkv?mb=<size>. Each file is generated on demand (raw video in
Matroska, deterministic per N), served with Content-Length, then deleted, so the
server never holds more than one file on disk. Bound to 127.0.0.1 only.
Never started for production jobs (see msd-process.yml: only when the private
job file carries a sim_fixture key).
"""
import os, subprocess, sys, tempfile, re
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

W, H, FPS = 1280, 720, 25
FRAME = W * H * 3 // 2  # yuv420p


def generate(path, mb, n):
    frames = max(1, (mb * 1024 * 1024) // FRAME)
    secs = frames / FPS
    subprocess.run([
        "ffmpeg", "-nostdin", "-y", "-v", "error", "-f", "lavfi",
        "-i", f"testsrc2=size={W}x{H}:rate={FPS}:duration={secs:.3f}",
        "-f", "lavfi", "-i", f"sine=frequency={200 + n}:duration={secs:.3f}",
        "-c:v", "rawvideo", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "64k",
        "-shortest", "-f", "matroska", path,
    ], check=True)


class H_(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def do_GET(self):
        u = urlparse(self.path)
        m = re.fullmatch(r"/f(\d{1,4})\.mkv", u.path)
        if not m:
            self.send_error(404); return
        n = int(m.group(1))
        mb = int((parse_qs(u.query).get("mb") or ["100"])[0])
        if not 1 <= mb <= 20000:
            self.send_error(400); return
        with tempfile.TemporaryDirectory(prefix="msd-fixture-", dir=os.environ.get("RUNNER_TEMP")) as d:
            fp = os.path.join(d, "f.mkv")
            try:
                generate(fp, mb, n)
            except Exception:
                self.send_error(500); return
            size = os.path.getsize(fp)
            self.send_response(200)
            self.send_header("Content-Type", "video/x-matroska")
            self.send_header("Content-Length", str(size))
            self.end_headers()
            try:
                with open(fp, "rb") as f:
                    while chunk := f.read(1 << 20):
                        self.wfile.write(chunk)
            except (BrokenPipeError, ConnectionResetError):
                pass


if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8765
    ThreadingHTTPServer(("127.0.0.1", port), H_).serve_forever()
