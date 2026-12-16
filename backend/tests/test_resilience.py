"""Audit items 7 and 10: restart-safe downloads, duplicate protection, integrity gate, parallel downloads."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import threading
import time

import pytest

from msd.errors import ApiError
from msd.fetcher import download_url
from test_inputs_http import _make_sample_mkv


class Srv:
    def __init__(self, files: dict, delay: float = 0.0, lie_about_length: bool = False):
        self.gets = 0
        self.lock = threading.Lock()
        outer = self

        class H(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_):
                pass

            def _body(self):
                return files.get(self.path.lstrip("/").split("?", 1)[0])

            def do_HEAD(self):
                b = self._body()
                self.send_response(200 if b else 404)
                self.send_header("Content-Length", str(len(b or b"")))
                self.end_headers()

            def do_GET(self):
                b = self._body()
                if b is None:
                    self.send_response(404); self.send_header("Content-Length", "0"); self.end_headers(); return
                with outer.lock:
                    outer.gets += 1
                time.sleep(delay)
                self.send_response(200)
                self.send_header("Content-Type", "video/x-matroska")
                self.send_header("Content-Length", str(len(b) + (5000 if lie_about_length else 0)))
                self.end_headers()
                self.wfile.write(b)
                self.close_connection = True

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), H)
        self.base = f"http://127.0.0.1:{self.httpd.server_port}"
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    def close(self):
        self.httpd.shutdown()


def _video(tmp_path, name="a.mkv"):
    p = tmp_path / name
    _make_sample_mkv(p, duration="1.0")
    return p.read_bytes()


def test_finished_file_is_not_downloaded_again_after_restart(tmp_path):
    data = _video(tmp_path)
    srv = Srv({"a.mkv": data})
    try:
        dest = tmp_path / "dl"
        first = download_url(f"{srv.base}/a.mkv", dest, connections=1, allow_private=True)
        assert first["reused"] is False
        gets_after_first = srv.gets
        second = download_url(f"{srv.base}/a.mkv", dest, connections=1, allow_private=True)
        assert second["reused"] is True
        # only the 4 KB probe is allowed; the body must not be fetched again
        assert srv.gets - gets_after_first == 1
        assert Path(second["path"]).read_bytes() == data
    finally:
        srv.close()


def test_truncated_download_is_rejected_and_leaves_no_final_file(tmp_path):
    srv = Srv({"a.mkv": _video(tmp_path)}, lie_about_length=True)
    try:
        dest = tmp_path / "dl"
        with pytest.raises(Exception):
            download_url(f"{srv.base}/a.mkv", dest, connections=1, allow_private=True)
        assert not (dest / "a.mkv").exists(), "an incomplete file must never look finished"
    finally:
        srv.close()


def test_same_links_twice_do_not_start_two_writers(ctx, client, tmp_path):
    ctx.allow_private_urls = True
    srv = Srv({"a.mkv": _video(tmp_path)}, delay=1.5)
    try:
        body = {"urls": [f"{srv.base}/a.mkv"], "connections": 1}
        a = client.post("/api/v1/inputs/links", json=body).json()
        b = client.post("/api/v1/inputs/links", json=body).json()
        assert a["id"] == b["id"]
        assert len(client.get("/api/v1/inputs/batches").json()["batches"]) == 1
    finally:
        srv.close()


def test_parallel_downloads_overlap_and_report_per_file_progress(ctx, client, tmp_path):
    ctx.allow_private_urls = True
    v = _video(tmp_path)
    srv = Srv({"a.mkv": v, "b.mkv": v + b"\0", "c.mkv": v + b"\0\0"}, delay=1.5)
    try:
        t0 = time.time()
        r = client.post("/api/v1/inputs/links", json={"urls": [f"{srv.base}/{n}.mkv" for n in "abc"], "connections": 1, "parallel": 3})
        bid = r.json()["id"]
        saw_rows = 0
        while time.time() - t0 < 60:
            st = client.get(f"/api/v1/inputs/batches/{bid}").json()
            saw_rows = max(saw_rows, len(st["progress"].get("files", [])))
            if st["state"] in ("ready", "failed"):
                break
            time.sleep(0.1)
        took = time.time() - t0
        assert st["state"] == "ready", st
        assert took < 4.0, f"three 1.5 s downloads took {took:.1f}s: they ran one after another"
        assert saw_rows == 3
    finally:
        srv.close()


def test_running_job_is_reported_interrupted_after_backend_restart(tmp_path):
    from msd.context import Context
    from msd.domain import attach
    from conftest import FakeProbes

    def make(session):
        c = Context(token="t" * 32, session_id=session, log_dir=str(tmp_path / f"logs-{session}"),
                    content_dir=str(tmp_path), probes=FakeProbes(), start_heartbeat=False)
        attach(c)
        return c

    a = make("first")
    job = a.jobs.create_streaming("b1", {"target_height": "360p"}, expected=3)
    a.close()  # the runtime keeps its disk; the process is gone

    b = make("second")
    try:
        got = b.jobs.get(job["id"])
        assert got["state"] == "interrupted"
        assert got["error"]["code"] == "runtime_restarted"
        assert b.jobs.delete(job["id"]) is None  # an interrupted job can be cleared, it is not 'active'
    finally:
        b.close()


def test_stale_work_folders_are_cleaned_but_outputs_are_kept(tmp_path):
    from msd.context import Context
    from msd.domain import attach
    from conftest import FakeProbes

    old = tmp_path / "msd-old" / "jobs" / "j1"
    (old / "work" / "item_0").mkdir(parents=True)
    (old / "work" / "item_0" / "tmp.bin").write_bytes(b"x" * 1000)
    (old / "outputs").mkdir()
    (old / "outputs" / "done.mkv").write_bytes(b"keep")
    c = Context(token="t" * 32, session_id="new", log_dir=str(tmp_path / "l"), content_dir=str(tmp_path), probes=FakeProbes(), start_heartbeat=False)
    attach(c)
    try:
        assert not (old / "work").exists()
        assert (old / "outputs" / "done.mkv").read_bytes() == b"keep"
    finally:
        c.close()
