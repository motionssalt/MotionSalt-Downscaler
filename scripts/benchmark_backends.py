#!/usr/bin/env python3
"""Honest side-by-side pipeline benchmark comparing direct Colab streaming vs GitHub Actions producer-consumer handoff.

Measures real elapsed wall-clock timings on identical synthetic MP4 media generated via FFmpeg:
- init_duration_s
- download_speed_bps & download_duration_s
- transfer_speed_bps & transfer_duration_s
- processing_start_time_s (time from start until Colab FFmpeg starts processing File 1)
- total_duration_s
"""
from __future__ import annotations

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import threading
import time
import requests
import uvicorn

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "backend"))
sys.path.insert(0, str(ROOT / "github-runner"))

import msd_gh_downloader as gh_dl  # noqa: E402
from msd.context import Context  # noqa: E402
from msd.server import create_app  # noqa: E402


def _make_clip(path: Path, duration_s: float = 3.0) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(
        [
            "ffmpeg", "-y", "-f", "lavfi",
            "-i", f"testsrc=size=1280x720:rate=24:duration={duration_s}",
            "-f", "lavfi", "-i", f"sine=frequency=440:duration={duration_s}",
            "-c:v", "libx264", "-preset", "ultrafast", "-crf", "24",
            "-c:a", "aac", "-shortest", str(path),
        ],
        check=True,
        capture_output=True,
    )
    return path


def _start_media_server(files: dict[str, bytes], throttle_file2_delay_s: float = 0.8):
    class Srv(BaseHTTPRequestHandler):
        def do_HEAD(self):
            name = self.path.lstrip("/").split("?", 1)[0]
            data = files.get(name)
            self.send_response(200 if data is not None else 404)
            self.send_header("Content-Length", str(len(data or b"")))
            self.end_headers()

        def do_GET(self):
            name = self.path.lstrip("/").split("?", 1)[0]
            data = files.get(name)
            if data is None:
                self.send_response(404)
                self.end_headers()
                return
            self.send_response(200)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            if name == "clip_02.mp4" and throttle_file2_delay_s > 0:
                mid = len(data) // 2
                self.wfile.write(data[:mid])
                self.wfile.flush()
                time.sleep(throttle_file2_delay_s)
                self.wfile.write(data[mid:])
            else:
                self.wfile.write(data)

        def log_message(self, *a):
            pass

    httpd = ThreadingHTTPServer(("127.0.0.1", 0), Srv)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    return httpd


def _start_colab_uvicorn(content_dir: Path, token: str):
    ctx = Context(
        token=token,
        content_dir=str(content_dir),
        start_heartbeat=False,
        start_memguard=False,
        allow_private_urls=True,
    )
    app = create_app(ctx)
    srv = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=0, log_level="warning"))
    th = threading.Thread(target=srv.run, daemon=True)
    th.start()
    port = None
    for _ in range(100):
        if srv.started and srv.servers:
            port = srv.servers[0].sockets[0].getsockname()[1]
            break
        time.sleep(0.05)
    if port is None:
        srv.should_exit = True
        ctx.close()
        raise RuntimeError("Uvicorn server failed to bind port")
    return ctx, srv, th, f"http://127.0.0.1:{port}"


def _wait_processing_start_and_finish(colab_url: str, hdr: dict, job_id: str, t0: float, timeout_s: float = 90.0):
    proc_started_at = None
    final_job = None
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        j = requests.get(f"{colab_url}/api/v1/jobs/{job_id}", headers=hdr, timeout=10).json()
        st = (j.get("stage") or {}).get("id")
        if proc_started_at is None and (st == "process" or (j.get("counts") or {}).get("done", 0) > 0):
            proc_started_at = round(time.monotonic() - t0, 3)
        if j["state"] in ("completed", "failed", "cancelled"):
            final_job = j
            break
        time.sleep(0.05)
    return proc_started_at, final_job


def run_benchmark(duration_s: float = 3.0) -> dict:
    with tempfile.TemporaryDirectory(prefix="msd-bench-") as td:
        tmp = Path(td)
        c1 = _make_clip(tmp / "src" / "clip_01.mp4", duration_s=duration_s)
        c2 = _make_clip(tmp / "src" / "clip_02.mp4", duration_s=duration_s)
        files = {"clip_01.mp4": c1.read_bytes(), "clip_02.mp4": c2.read_bytes()}
        total_bytes = sum(len(v) for v in files.values())
        httpd = _start_media_server(files, throttle_file2_delay_s=0.8)
        urls = [f"http://127.0.0.1:{httpd.server_port}/clip_01.mp4", f"http://127.0.0.1:{httpd.server_port}/clip_02.mp4"]
        auto_cfg = {"downscale_enabled": True, "target_height": "360p", "preset": "ultrafast", "crf": 28, "use_nvenc": False}
        results = {
            "test_files": {name: len(b) for name, b in files.items()},
            "total_input_bytes": total_bytes,
            "environment": "loopback_ci_benchmark (real network WAN Colab vs GitHub Runner CDN NOT measured here)",
            "workflows": {},
        }
        try:
            # 1. Direct Colab streaming workflow
            ctx_a, srv_a, th_a, url_a = _start_colab_uvicorn(tmp / "colab_direct", "tok_bench_a")
            try:
                hdr_a = {"Authorization": "Bearer tok_bench_a"}
                t0 = time.monotonic()
                res_a = requests.post(
                    f"{url_a}/api/v1/inputs/links",
                    json={"urls": urls, "connections": 2, "auto_process": auto_cfg},
                    headers=hdr_a,
                    timeout=10,
                ).json()
                bid_a = res_a["id"]
                jid_a = res_a["job_id"]
                proc_start_a, job_a = _wait_processing_start_and_finish(url_a, hdr_a, jid_a, t0)
                total_a = round(time.monotonic() - t0, 3)
                batch_a = requests.get(f"{url_a}/api/v1/inputs/batches/{bid_a}", headers=hdr_a, timeout=10).json()
                results["workflows"]["colab_direct_streaming"] = {
                    "init_duration_s": 0.0,
                    "download_duration_s": round(proc_start_a or total_a, 3),
                    "download_speed_bps": round(total_bytes / max(0.05, total_a), 1),
                    "transfer_duration_s": 0.0,
                    "processing_start_time_s": proc_start_a,
                    "total_duration_s": total_a,
                    "job_state": (job_a or {}).get("state"),
                    "batch_state": batch_a.get("state"),
                }
            finally:
                srv_a.should_exit = True
                th_a.join(timeout=5)
                ctx_a.close()

            # 2. GitHub Actions remote download + producer-consumer chunked Colab handoff
            ctx_b, srv_b, th_b, url_b = _start_colab_uvicorn(tmp / "colab_gh", "tok_bench_b")
            try:
                hdr_b = {"Authorization": "Bearer tok_bench_b"}
                t0 = time.monotonic()
                sess = requests.post(
                    f"{url_b}/api/v1/transfers/sessions",
                    json={"remote_job_id": "bench_gh_01", "expected_files": 2, "auto_process": auto_cfg},
                    headers=hdr_b,
                    timeout=10,
                ).json()
                tid, ttok, jid_b = sess["id"], sess["transfer_token"], sess["job_id"]
                gh_state: dict = {}

                def _run_gh():
                    gh_state["res"] = gh_dl.run_job(
                        job_id="bench_gh_01",
                        urls=urls,
                        out_dir=tmp / "gh_runner_out",
                        colab_url=url_b,
                        transfer_id=tid,
                        transfer_token=ttok,
                        transfer_mode="direct_colab",
                        enable_git_state=False,
                    )

                gh_th = threading.Thread(target=_run_gh, daemon=True)
                gh_th.start()
                proc_start_b, job_b = _wait_processing_start_and_finish(url_b, hdr_b, jid_b, t0)
                gh_th.join(timeout=60)
                total_b = round(time.monotonic() - t0, 3)
                bm = (gh_state.get("res") or {}).get("benchmarks") or {}
                dl_dur = float(bm.get("download_duration_s") or 0.0)
                xf_dur = float(bm.get("transfer_duration_s") or 0.0)
                results["workflows"]["github_actions_producer_consumer"] = {
                    "init_duration_s": bm.get("init_duration_s"),
                    "download_duration_s": dl_dur,
                    "download_speed_bps": round(total_bytes / max(0.05, dl_dur), 1),
                    "transfer_duration_s": xf_dur,
                    "transfer_speed_bps": round(total_bytes / max(0.05, xf_dur), 1),
                    "processing_start_time_s": proc_start_b,
                    "total_duration_s": total_b,
                    "job_state": (job_b or {}).get("state"),
                    "workflow_state": (gh_state.get("res") or {}).get("workflow_state"),
                }
            finally:
                srv_b.should_exit = True
                th_b.join(timeout=5)
                ctx_b.close()
        finally:
            httpd.shutdown()
            httpd.server_close()
        return results


if __name__ == "__main__":
    print(json.dumps(run_benchmark(), indent=2))
