"""Benchmark backend.msd.fetcher.download_url against a local range server that caps each connection's rate.
Purpose: show when several connections help (per-connection caps) and when they do not (a link-wide cap).
This is an emulation on loopback, NOT a measurement of Colab, the tunnel or any real host."""
import http.server, socketserver, threading, time, sys, os, tempfile, statistics, json
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "backend"))
from msd.fetcher import download_url

SIZE = int(os.environ.get("BENCH_MB", "64")) * 1048576
PER_CONN = float(os.environ.get("BENCH_CONN_MBPS", "8")) * 1048576   # bytes/s each connection may use
LINK = float(os.environ.get("BENCH_LINK_MBPS", "0")) * 1048576        # 0 = no link-wide cap
lock = threading.Lock(); bucket = {"t": time.monotonic()}

class H(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *a): pass
    def do_GET(self):
        start, end = 0, SIZE - 1
        r = self.headers.get("Range")
        if r:
            a, b = r.split("=")[1].split("-"); start = int(a); end = int(b) if b else SIZE - 1
            self.send_response(206); self.send_header("Content-Range", f"bytes {start}-{end}/{SIZE}")
        else:
            self.send_response(200)
        self.send_header("Content-Type", "video/mp4"); self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(end - start + 1)); self.end_headers()
        sent, chunk, t0 = 0, 65536, time.monotonic()
        try:
            while start + sent <= end:
                n = min(chunk, end - start - sent + 1)
                self.wfile.write(b"\0" * n); sent += n
                time.sleep(max(0, sent / PER_CONN - (time.monotonic() - t0)))
                if LINK:
                    with lock:
                        bucket["t"] = max(bucket["t"], time.monotonic()) + n / LINK
                        wait = bucket["t"] - time.monotonic()
                    if wait > 0: time.sleep(wait)
        except (BrokenPipeError, ConnectionResetError): pass

class S(socketserver.ThreadingMixIn, http.server.HTTPServer): daemon_threads = True
srv = S(("127.0.0.1", 0), H); threading.Thread(target=srv.serve_forever, daemon=True).start()
url = f"http://127.0.0.1:{srv.server_port}/bench.mp4"
res = {}
for conns in (1, 2, 4, 8, 16):
    runs = []
    for _ in range(2):
        d = Path(tempfile.mkdtemp()); t = time.monotonic()
        download_url(url, d, connections=conns, allow_private=True)
        dt = time.monotonic() - t
        assert (d / "bench.mp4").stat().st_size == SIZE
        runs.append(SIZE / 1048576 / dt)
    res[conns] = round(statistics.mean(runs), 1)
print(json.dumps({"size_mb": SIZE // 1048576, "per_connection_cap_mbps": PER_CONN / 1048576,
                  "link_cap_mbps": LINK / 1048576, "mb_per_s_by_connections": res}))
