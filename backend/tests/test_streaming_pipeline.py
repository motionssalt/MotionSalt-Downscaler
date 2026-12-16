"""Auto-process: each video is processed as soon as it has downloaded, while the next download is still running."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import subprocess
import threading
import time

from msd.errors import ApiError
from test_inputs_http import _make_sample_mkv


class _SlowSecondServer:
    """Serves a.mkv at once and b.mkv only after `gate` is set, so we can observe ordering."""

    def __init__(self, a: bytes, b: bytes):
        self.gate = threading.Event()
        self.a_served = threading.Event()
        parent = self

        class H(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_):
                pass

            def _body(self):
                name = self.path.lstrip("/").split("?", 1)[0]
                return {"a.mkv": a, "b.mkv": b}.get(name), name

            def do_HEAD(self):
                body, _ = self._body()
                self.send_response(200 if body else 404)
                self.send_header("Content-Length", str(len(body or b"")))
                self.send_header("Content-Type", "video/x-matroska")
                self.end_headers()

            def do_GET(self):
                body, name = self._body()
                if body is None:
                    self.send_response(404); self.send_header("Content-Length", "0"); self.end_headers(); return
                if name == "b.mkv":
                    parent.gate.wait(30)
                else:
                    parent.a_served.set()
                self.send_response(200)
                self.send_header("Content-Length", str(len(body)))
                self.send_header("Content-Type", "video/x-matroska")
                self.end_headers()
                self.wfile.write(body)

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), H)
        self.base = f"http://127.0.0.1:{self.httpd.server_port}"
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    def close(self):
        self.gate.set()
        self.httpd.shutdown()


def _wait(pred, timeout=90):
    end = time.time() + timeout
    while time.time() < end:
        v = pred()
        if v:
            return v
        time.sleep(0.2)
    raise AssertionError("timed out")


def test_first_video_is_processed_before_second_finishes_downloading(ctx, client, tmp_path):
    ctx.allow_private_urls = True
    a, b = tmp_path / "a.mkv", tmp_path / "b.mkv"
    _make_sample_mkv(a, width=1280, height=720, duration="1.0")
    _make_sample_mkv(b, width=1280, height=720, duration="1.0")
    srv = _SlowSecondServer(a.read_bytes(), b.read_bytes())
    try:
        cfg = {"downscale_enabled": True, "target_height": "360p", "preset": "ultrafast", "crf": 28, "output_format": "mkv"}
        r = client.post("/api/v1/inputs/links", json={"urls": [f"{srv.base}/a.mkv", f"{srv.base}/b.mkv"], "connections": 1, "auto_process": cfg})
        assert r.status_code == 202, r.text
        batch = r.json()
        jid = batch["job_id"]
        assert batch["auto_process"] is True

        # b.mkv is blocked on the server, so only a.mkv can have been processed.
        job = _wait(lambda: (lambda j: j if j["counts"]["done"] >= 1 else None)(client.get(f"/api/v1/jobs/{jid}").json()))
        assert job["state"] == "running", job["state"]
        assert job["counts"]["done"] == 1 and job["counts"]["total"] == 2
        bst = client.get(f"/api/v1/inputs/batches/{batch['id']}").json()
        assert bst["state"] == "downloading", "second download must still be running while the first is processed"

        srv.gate.set()
        final = _wait(lambda: (lambda j: j if j["state"] in ("completed", "failed", "cancelled") else None)(client.get(f"/api/v1/jobs/{jid}").json()))
        assert final["state"] == "completed", final
        assert final["counts"] == {"done": 2, "total": 2, "failed": 0, "remaining": 0}
        assert all(x["status"] == "ok" for x in final["results"])
        outs = sorted(Path(final["output_dir"]).rglob("*.mkv"))
        assert len(outs) == 2
        for o in outs:
            probe = subprocess.run(["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries", "stream=height", "-of", "csv=p=0", str(o)], capture_output=True, text=True).stdout.strip()
            assert probe == "360"
    finally:
        srv.close()


def test_streaming_job_fails_cleanly_when_nothing_downloads(ctx, client):
    ctx.allow_private_urls = True
    srv = _SlowSecondServer(b"x", b"y")
    try:
        r = client.post("/api/v1/inputs/links", json={"urls": [f"{srv.base}/missing.mkv"], "connections": 1, "auto_process": {"target_height": "360p"}})
        jid = r.json()["job_id"]
        final = _wait(lambda: (lambda j: j if j["state"] in ("completed", "failed", "cancelled") else None)(client.get(f"/api/v1/jobs/{jid}").json()), 30)
        assert final["state"] == "failed"
        assert final["error"]["message"]
    finally:
        srv.close()


def test_normal_links_without_auto_process_are_unchanged(ctx, client, tmp_path):
    ctx.allow_private_urls = True
    a = tmp_path / "a.mkv"
    _make_sample_mkv(a, duration="1.0")
    srv = _SlowSecondServer(a.read_bytes(), a.read_bytes())
    try:
        r = client.post("/api/v1/inputs/links", json={"urls": [f"{srv.base}/a.mkv"], "connections": 1})
        assert "job_id" not in r.json()
        bid = r.json()["id"]
        st = _wait(lambda: (lambda x: x if x["state"] in ("ready", "failed") else None)(client.get(f"/api/v1/inputs/batches/{bid}").json()))
        assert st["state"] == "ready" and len(st["items"]) == 1
        assert client.get("/api/v1/jobs").json()["jobs"] == []
    finally:
        srv.close()
