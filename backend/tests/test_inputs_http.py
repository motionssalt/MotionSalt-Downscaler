"""Tests for HTTP(S) segmented download, resume, unknown length, HTML rejection, Drive confirm, ZIP & FFprobe inspect."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import hashlib
import io
from pathlib import Path
import subprocess
import threading
import time
import zipfile

from fastapi.testclient import TestClient
import pytest

from msd.context import Context
from msd.domain import attach
from msd.errors import ApiError
from msd.fetcher import _resolve_drive_confirm, download_url, safe_extract_zip
from msd.media import drive_link, inspect_video, public_addresses
from msd.server import create_app


def _make_sample_mkv(path: Path, *, width: int = 1280, height: int = 720, duration: str = "1.0"):
    subprocess.run(
        [
            "ffmpeg", "-y",
            "-f", "lavfi", "-i", f"testsrc=size={width}x{height}:rate=24:duration={duration}",
            "-f", "lavfi", "-i", f"sine=frequency=440:duration={duration}",
            "-f", "lavfi", "-i", f"sine=frequency=660:duration={duration}",
            "-map", "0:v:0", "-map", "1:a:0", "-map", "2:a:0",
            "-metadata:s:a:0", "language=eng", "-metadata:s:a:0", "title=English",
            "-metadata:s:a:1", "language=jpn", "-metadata:s:a:1", "title=Japanese",
            "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
            "-c:a", "aac",
            str(path),
        ],
        check=True,
        capture_output=True,
    )


class _TestMediaServer:
    def __init__(self, files: dict[str, bytes], *, html_paths=(), unknown_len_paths=()):
        self.files = files
        self.html_paths = set(html_paths)
        self.unknown_len_paths = set(unknown_len_paths)
        self.requests = []
        parent = self

        class Handler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, *_args):
                pass

            def do_GET(self):
                parent.requests.append((self.path, self.headers.get("Range")))
                name = self.path.lstrip("/").split("?", 1)[0]
                if name in parent.html_paths:
                    body = b"<!doctype html><html><body>Login required</body></html>"
                    self.send_response(200)
                    self.send_header("Content-Type", "text/html; charset=utf-8")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                    return
                if name not in parent.files:
                    self.send_response(404)
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                data = parent.files[name]
                if name in parent.unknown_len_paths:
                    # Unknown Content-Length, no Range support (HTTP/1.0-like or Connection: close without Content-Length)
                    self.close_connection = True
                    self.send_response(200)
                    self.send_header("Content-Type", "video/x-matroska")
                    self.send_header("Content-Disposition", f'attachment; filename="{name}"')
                    self.end_headers()
                    for off in range(0, len(data), 16384):
                        self.wfile.write(data[off : off + 16384])
                        self.wfile.flush()
                    return

                rng = self.headers.get("Range")
                if rng and rng.startswith("bytes="):
                    spec = rng[len("bytes=") :]
                    s_str, e_str = spec.split("-", 1)
                    start = int(s_str) if s_str else 0
                    end = int(e_str) if e_str else len(data) - 1
                    end = min(end, len(data) - 1)
                    chunk = data[start : end + 1]
                    self.send_response(206)
                    self.send_header("Content-Type", "application/octet-stream")
                    self.send_header("Accept-Ranges", "bytes")
                    self.send_header("Content-Range", f"bytes {start}-{end}/{len(data)}")
                    self.send_header("Content-Length", str(len(chunk)))
                    self.send_header("Content-Disposition", f'attachment; filename="{name}"')
                    self.end_headers()
                    self.wfile.write(chunk)
                    return

                self.send_response(200)
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Accept-Ranges", "bytes")
                self.send_header("Content-Length", str(len(data)))
                self.send_header("Content-Disposition", f'attachment; filename="{name}"')
                self.end_headers()
                self.wfile.write(data)

        self.srv = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.thread = threading.Thread(target=self.srv.serve_forever, daemon=True)
        self.thread.start()

    @property
    def base_url(self) -> str:
        return f"http://127.0.0.1:{self.srv.server_address[1]}"

    def close(self):
        self.srv.shutdown()
        self.srv.server_close()


def test_ssrf_blocks_private_ips():
    with pytest.raises(ApiError) as e:
        public_addresses("127.0.0.1", 80, allow_private=False)
    assert e.value.code == "not_public"


def test_drive_link_normalization_and_interstitial_parsing():
    u1, is_d1 = drive_link("https://drive.google.com/file/d/1AbCdEfGhIjKlMnOpQrStUvWxYz_01234/view?usp=sharing")
    assert is_d1
    assert "1AbCdEfGhIjKlMnOpQrStUvWxYz_01234" in u1
    assert "confirm=t" in u1

    html = (
        b'<html><body><form id="download-form" action="https://drive.usercontent.google.com/download">'
        b'<input type="hidden" name="id" value="FILE123">'
        b'<input type="hidden" name="export" value="download">'
        b'<input type="hidden" name="confirm" value="t">'
        b'<input type="hidden" name="uuid" value="abc-999">'
        b"</form></body></html>"
    )
    resolved = _resolve_drive_confirm(html, "https://drive.google.com/uc?id=FILE123&export=download")
    assert resolved is not None
    assert "uuid=abc-999" in resolved and "confirm=t" in resolved


def test_http_segmented_download_resume_and_unknown_length(tmp_path):
    big_blob = (b"MotionSaltSegmentPayload01234567" * 90000)  # ~2.88 MB (> MIN_SPLIT_BYTES)
    stream_blob = (b"StreamChunkWithoutLength" * 4000)
    srv = _TestMediaServer(
        {"big.mkv": big_blob, "stream.mkv": stream_blob},
        html_paths={"page.html"},
        unknown_len_paths={"stream.mkv"},
    )
    try:
        # 1. Multi-connection segmented download
        res = download_url(f"{srv.base_url}/big.mkv", tmp_path / "d1", connections=4, allow_private=True)
        assert res["connections_used"] == 4
        assert hashlib.sha256(Path(res["path"]).read_bytes()).hexdigest() == hashlib.sha256(big_blob).hexdigest()

        # 2. Segmented resume after mid-transfer cancellation
        cancel_ev = threading.Event()
        seen_events = []

        def cancel_after_chunk(p):
            seen_events.append(p)
            if p["bytes"] >= 600_000:
                cancel_ev.set()

        with pytest.raises(ApiError) as ce:
            download_url(
                f"{srv.base_url}/big.mkv",
                tmp_path / "d_resume",
                connections=4,
                allow_private=True,
                cancel_event=cancel_ev,
                on_progress=cancel_after_chunk,
            )
        assert ce.value.code == "cancelled"
        seg_meta = tmp_path / "d_resume" / "big.mkv.part.seg.json"
        assert seg_meta.exists()

        resumed_events = []
        res2 = download_url(
            f"{srv.base_url}/big.mkv",
            tmp_path / "d_resume",
            connections=4,
            allow_private=True,
            on_progress=resumed_events.append,
        )
        assert not seg_meta.exists()
        assert hashlib.sha256(Path(res2["path"]).read_bytes()).hexdigest() == hashlib.sha256(big_blob).hexdigest()
        assert resumed_events and resumed_events[0]["bytes"] >= 600_000

        # 3. Unknown Content-Length does not invent a fake percentage
        unknown_events = []
        res3 = download_url(
            f"{srv.base_url}/stream.mkv",
            tmp_path / "d_stream",
            connections=4,
            allow_private=True,
            on_progress=unknown_events.append,
        )
        assert res3["size_bytes"] == len(stream_blob)
        assert unknown_events
        assert all(ev["pct"] is None and ev["total"] is None for ev in unknown_events)

        # 4. HTML rejection
        with pytest.raises(ApiError) as he:
            download_url(f"{srv.base_url}/page.html", tmp_path / "d_html", allow_private=True)
        assert he.value.code == "not_media"
    finally:
        srv.close()


def test_zip_slip_blocked_and_http_batch_inspect_select(tmp_path):
    # Zip-slip protection test
    bad_zip = tmp_path / "bad.zip"
    with zipfile.ZipFile(bad_zip, "w") as zf:
        zf.writestr("../../evil.txt", "nope")
    with pytest.raises(ApiError) as ze:
        safe_extract_zip(bad_zip, tmp_path / "out")
    assert ze.value.code == "unsafe_zip"

    # Real video + external subtitle ZIP served over HTTP -> Inspect -> Q4 Select
    vid1 = tmp_path / "Ep01.mkv"
    vid2 = tmp_path / "Ep02.mkv"
    _make_sample_mkv(vid1, width=1280, height=720, duration="1.0")
    _make_sample_mkv(vid2, width=640, height=360, duration="1.0")

    zbuf = io.BytesIO()
    with zipfile.ZipFile(zbuf, "w") as zf:
        zf.write(vid1, arcname="Show/Ep01.mkv")
        zf.write(vid2, arcname="Show/Ep02.mkv")
        zf.writestr("Show/Ep01.en.srt", "1\n00:00:00,000 --> 00:00:00,800\nHello\n")

    srv = _TestMediaServer({"bundle.zip": zbuf.getvalue()})
    ctx = Context(token="tok-http-1234", content_dir=str(tmp_path / "content"), session_id="http1")
    ctx.allow_private_urls = True
    attach(ctx)
    app = create_app(ctx)
    client = TestClient(app)
    hdrs = {"Authorization": "Bearer tok-http-1234"}
    try:
        r = client.post("/api/v1/inputs/links", headers=hdrs, json={"urls": [f"{srv.base_url}/bundle.zip"], "connections": 2})
        assert r.status_code == 202
        bid = r.json()["id"]

        for _ in range(80):
            st = client.get(f"/api/v1/inputs/batches/{bid}", headers=hdrs).json()
            if st["state"] == "ready":
                break
            time.sleep(0.1)
        assert st["state"] == "ready"
        assert len(st["items"]) == 2
        by_name = {it["filename"]: it for it in st["items"]}

        # Inspect metadata assertions
        ep1 = by_name["Ep01.mkv"]
        assert ep1["probe"]["resolution"] == "1280x720"
        assert ep1["probe"]["audio_count"] == 2
        assert ep1["probe"]["audio_tracks"][0]["language"] == "eng"
        assert ep1["probe"]["audio_tracks"][1]["language"] == "jpn"
        assert len(ep1["external_subtitles"]) == 1
        assert ep1["external_subtitles"][0]["filename"] == "Ep01.en.srt"

        # Q4 selection: select only Ep01.mkv
        sel = client.post(
            f"/api/v1/inputs/batches/{bid}/select",
            headers=hdrs,
            json={"selected_ids": [ep1["id"]]},
        ).json()
        assert sel["selection"]["selected_count"] == 1
        assert sel["selection"]["total_count"] == 2
        assert sel["selection"]["selected_bytes"] == ep1["probe"]["size_bytes"]

        # Select All / Deselect All
        all_sel = client.post(f"/api/v1/inputs/batches/{bid}/select", headers=hdrs, json={"select_all": True}).json()
        assert all_sel["selection"]["selected_count"] == 2
        none_sel = client.post(f"/api/v1/inputs/batches/{bid}/select", headers=hdrs, json={"select_all": False}).json()
        assert none_sel["selection"]["selected_count"] == 0
    finally:
        ctx.close()
        srv.close()
