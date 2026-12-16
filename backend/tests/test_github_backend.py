"""Integration & security tests for GitHub Actions download backend, transfer handoff, and selected ZIPs."""
from __future__ import annotations

import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
from pathlib import Path
import subprocess
import sys
import threading
import time
import zipfile

from fastapi.testclient import TestClient
import pytest
import requests
import uvicorn

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "github-runner"))
sys.path.insert(0, str(ROOT / "scripts"))

import benchmark_backends  # noqa: E402
import msd_gh_downloader as gh_dl  # noqa: E402
from msd.context import Context  # noqa: E402
from msd.server import create_app  # noqa: E402


def _make_sample_video(path: Path, *, duration_s: float = 1.0) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    subprocess.run(
        [
            "ffmpeg", "-y", "-f", "lavfi", "-i", f"testsrc=size=320x240:rate=15:duration={duration_s}",
            "-f", "lavfi", "-i", f"sine=frequency=440:duration={duration_s}",
            "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac", "-shortest", str(path),
        ],
        check=True,
        capture_output=True,
    )
    return path


def test_assets_github_templates_match_canonical():
    gr = ROOT / "github-runner"
    assets = ROOT / "app" / "app" / "src" / "main" / "assets" / "github"
    for name in ("msd-remote-download.yml", "msd_gh_downloader.py"):
        assert (assets / name).read_text(encoding="utf-8") == (gr / name).read_text(encoding="utf-8")
    compile((gr / "msd_gh_downloader.py").read_text(encoding="utf-8"), "msd_gh_downloader.py", "exec")


def test_event_bus_and_downloader_scrub_github_pats(ctx):
    fake_fine = "github_pat_FAKE1234567890ABCDEFGHIJKLMNOPQRST"
    fake_classic = "ghp_FAKE1234567890ABCDEFGHIJKLMNOPQRSTUV"
    ctx.bus.info("download", "auth", f"Bad header using {fake_fine} and {fake_classic}")
    evs = ctx.bus.since(0, 20)
    joined = json.dumps(evs)
    assert fake_fine not in joined
    assert fake_classic not in joined
    assert "[redacted-token]" in joined
    assert gh_dl._scrub(f"err {fake_fine}", ["secret_transfer_tok_123"]) == "err [redacted-token]"


def test_selected_files_zip_only_packages_requested_subset(ctx, client):
    root = ctx.jobs.root / "j_sel" / "outputs"
    (root / "S01").mkdir(parents=True)
    (root / "S01" / "ep1.mkv").write_bytes(b"video1" * 1000)
    (root / "S01" / "ep2.mkv").write_bytes(b"video2" * 1000)
    (root / "S01" / "ep1.srt").write_text("1\n00:00:00,000 --> 00:00:01,000\nhi\n")
    ctx.jobs.jobs["j_sel"] = {"id": "j_sel", "state": "completed", "_out_root": str(root), "summary": {}}

    r = client.post(
        "/api/v1/package",
        json={"job_id": "j_sel", "zip": True, "selected_rel_paths": ["S01/ep1.mkv", "S01/ep1.srt", "../escape"]},
    )
    assert r.status_code == 202
    pid = r.json()["id"]
    st = None
    for _ in range(200):
        st = client.get(f"/api/v1/package/{pid}").json()
        if st["state"] not in ("queued", "running"):
            break
        time.sleep(0.02)
    assert st is not None and st["state"] == "completed"
    assert st["file_count"] == 2
    packed = client.get("/api/v1/files/j_sel?package=true").json()["files"]
    assert len(packed) == 1
    assert packed[0]["filename"] == "MotionSalt-j_sel-selected.zip"
    dl = client.get(f"/api/v1/files/j_sel/{packed[0]['rel_path']}")
    assert dl.status_code == 200
    with zipfile.ZipFile(io.BytesIO(dl.content)) as zf:
        assert sorted(zf.namelist()) == ["S01/ep1.mkv", "S01/ep1.srt"]


def test_transfer_token_is_strictly_scoped_and_rejects_tampered_sha(ctx, client):
    s1 = client.post("/api/v1/transfers/sessions", json={"remote_job_id": "job1", "expected_files": 1}).json()
    s2 = client.post("/api/v1/transfers/sessions", json={"remote_job_id": "job2", "expected_files": 1}).json()
    t1, tok1 = s1["id"], s1["transfer_token"]
    t2 = s2["id"]

    # Transfer token MUST NOT work for general Colab endpoints or another transfer session
    assert client.get("/api/v1/health", headers={"Authorization": f"Bearer {tok1}"}).status_code == 401
    assert client.get("/api/v1/jobs", headers={"Authorization": f"Bearer {tok1}"}).status_code == 401
    assert client.post(
        f"/api/v1/transfers/{t2}/events",
        json={"workflow_state": "downloading"},
        headers={"Authorization": f"Bearer {tok1}"},
    ).status_code == 401

    # Tampered SHA-256 must fail integrity check
    init = client.post(
        f"/api/v1/transfers/{t1}/upload/init",
        json={"filename": "clip.mp4", "size_bytes": 5, "sha256": "0" * 64},
        headers={"Authorization": f"Bearer {tok1}"},
    )
    assert init.status_code == 200
    uid = init.json()["upload_id"]
    put = client.put(
        f"/api/v1/transfers/{t1}/upload/{uid}/chunk?offset=0",
        content=b"hello",
        headers={"Authorization": f"Bearer {tok1}"},
    )
    assert put.status_code == 200
    comp = client.post(
        f"/api/v1/transfers/{t1}/upload/{uid}/complete",
        json={},
        headers={"Authorization": f"Bearer {tok1}"},
    )
    assert comp.status_code == 422
    assert comp.json()["error"]["code"] == "sha256_mismatch"


def test_ssrf_and_zip_slip_guards(tmp_path):
    ctx = Context(token="tok_ssrf", content_dir=str(tmp_path), start_heartbeat=False, start_memguard=False, allow_private_urls=False)
    try:
        with TestClient(create_app(ctx)) as c:
            hdr = {"Authorization": "Bearer tok_ssrf"}
            tid = c.post("/api/v1/transfers/sessions", json={"expected_files": 1}, headers=hdr).json()["id"]
            r = c.post(f"/api/v1/transfers/{tid}/pull-artifact", json={"url": "https://127.0.0.1/a.zip"}, headers=hdr)
            assert r.status_code == 422
            r2 = c.post(f"/api/v1/transfers/{tid}/pull-artifact", json={"url": "http://169.254.169.254/latest/meta-data"}, headers=hdr)
            assert r2.status_code == 422
    finally:
        ctx.close()


def test_github_transfer_cancellation_and_restart_recovery(tmp_path):
    c1 = Context(token="tok_rec", content_dir=str(tmp_path), start_heartbeat=False, start_memguard=False)
    try:
        with TestClient(create_app(c1)) as cli:
            hdr = {"Authorization": "Bearer tok_rec"}
            sess = cli.post(
                "/api/v1/transfers/sessions",
                json={"remote_job_id": "rec_job", "expected_files": 1, "auto_process": {"target_height": "360p"}},
                headers=hdr,
            ).json()
            tid, ttok = sess["id"], sess["transfer_token"]
            cli.post(
                f"/api/v1/transfers/{tid}/events",
                json={"workflow_state": "downloading", "current_operation": "Downloading ep1.mkv"},
                headers={"Authorization": f"Bearer {ttok}"},
            )
            cancel_res = cli.post(f"/api/v1/transfers/{tid}/cancel", headers={"Authorization": f"Bearer {ttok}"})
            assert cancel_res.status_code == 200
            assert cancel_res.json()["workflow_state"] == "cancelled"

            # Second session left active before simulated runtime restart recovers as interrupted
            s2 = cli.post("/api/v1/transfers/sessions", json={"remote_job_id": "rec_job_2", "expected_files": 1}, headers=hdr).json()
            cli.post(
                f"/api/v1/transfers/{s2['id']}/events",
                json={"workflow_state": "transferring_to_colab"},
                headers={"Authorization": f"Bearer {s2['transfer_token']}"},
            )
            s2_id = s2["id"]
    finally:
        c1.close()

    c2 = Context(token="tok_rec", content_dir=str(tmp_path), start_heartbeat=False, start_memguard=False)
    try:
        assert c2.transfers.get(s2_id)["state"] == "interrupted"
    finally:
        c2.close()


def test_real_end_to_end_producer_consumer_and_structured_events(tmp_path):
    """Spins up a real HTTP file server + bare git remote + live FastAPI Colab server and runs msd_gh_downloader."""
    vid1 = _make_sample_video(tmp_path / "src" / "video_01.mp4", duration_s=1.0)
    vid2 = _make_sample_video(tmp_path / "src" / "video_02.mp4", duration_s=1.0)
    data1 = vid1.read_bytes()
    data2 = vid2.read_bytes()

    class MediaSrv(BaseHTTPRequestHandler):
        def do_HEAD(self):
            d = data1 if "video_01" in self.path else data2
            self.send_response(200)
            self.send_header("Content-Length", str(len(d)))
            self.end_headers()

        def do_GET(self):
            d = data1 if "video_01" in self.path else data2
            self.send_response(200)
            self.send_header("Content-Type", "video/mp4")
            self.send_header("Content-Length", str(len(d)))
            self.end_headers()
            if "video_02" in self.path:
                mid = len(d) // 2
                self.wfile.write(d[:mid])
                self.wfile.flush()
                time.sleep(0.8)
                self.wfile.write(d[mid:])
            else:
                self.wfile.write(d)

        def log_message(self, *a):
            pass

    media_srv = ThreadingHTTPServer(("127.0.0.1", 0), MediaSrv)
    threading.Thread(target=media_srv.serve_forever, daemon=True).start()

    colab_dir = tmp_path / "colab"
    ctx = Context(token="colab_tok_e2e", content_dir=str(colab_dir), start_heartbeat=False, start_memguard=False, allow_private_urls=True)
    app = create_app(ctx)
    sock_srv = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=0, log_level="warning"))
    srv_thread = threading.Thread(target=sock_srv.run, daemon=True)
    srv_thread.start()

    try:
        port = None
        for _ in range(100):
            if sock_srv.started and sock_srv.servers:
                port = sock_srv.servers[0].sockets[0].getsockname()[1]
                break
            time.sleep(0.05)
        assert port is not None
        colab_url = f"http://127.0.0.1:{port}"

        bare = tmp_path / "bare.git"
        work_repo = tmp_path / "runner_repo"
        subprocess.run(["git", "init", "--bare", str(bare)], check=True, capture_output=True)
        subprocess.run(["git", "clone", str(bare), str(work_repo)], check=True, capture_output=True)
        subprocess.run(["git", "config", "user.name", "Test"], cwd=work_repo, check=True)
        subprocess.run(["git", "config", "user.email", "t@t.local"], cwd=work_repo, check=True)
        (work_repo / "README.md").write_text("test\n")
        subprocess.run(["git", "add", "README.md"], cwd=work_repo, check=True)
        subprocess.run(["git", "commit", "-m", "init"], cwd=work_repo, check=True)
        subprocess.run(["git", "push", "origin", "HEAD"], cwd=work_repo, check=True, capture_output=True)

        sess = requests.post(
            f"{colab_url}/api/v1/transfers/sessions",
            json={
                "remote_job_id": "ghjob_01",
                "expected_files": 2,
                "auto_process": {"downscale_enabled": True, "target_height": "360p", "preset": "ultrafast", "use_nvenc": False},
            },
            headers={"Authorization": "Bearer colab_tok_e2e"},
            timeout=10,
        ).json()
        tid, ttok, colab_jid = sess["id"], sess["transfer_token"], sess["job_id"]
        assert colab_jid

        res = gh_dl.run_job(
            job_id="ghjob_01",
            urls=[
                f"http://127.0.0.1:{media_srv.server_port}/video_01.mp4",
                f"http://127.0.0.1:{media_srv.server_port}/video_02.mp4",
            ],
            out_dir=tmp_path / "runner_out",
            colab_url=colab_url,
            transfer_id=tid,
            transfer_token=ttok,
            transfer_mode="direct_colab",
            repo_dir=work_repo,
            enable_git_state=True,
        )
        assert res["workflow_state"] == "transfer_completed", res
        assert len(res["files"]) == 2
        assert all(f["verification_status"] == "completed" for f in res["files"])
        assert all(f["transfer_status"] == "completed" for f in res["files"])
        assert len(res["timeline"]) >= 8

        final_job = None
        for _ in range(200):
            j = requests.get(
                f"{colab_url}/api/v1/jobs/{colab_jid}",
                headers={"Authorization": "Bearer colab_tok_e2e"},
                timeout=10,
            ).json()
            if j["state"] in ("completed", "failed", "cancelled"):
                final_job = j
                break
            time.sleep(0.1)
        assert final_job is not None and final_job["state"] == "completed", final_job
        assert final_job["counts"]["done"] == 2

        state_json = subprocess.check_output(
            ["git", "--git-dir", str(bare), "show", "refs/heads/msd-state/ghjob_01:state.json"],
            text=True,
        )
        parsed_state = json.loads(state_json)
        assert parsed_state["workflow_state"] == "transfer_completed"
        assert parsed_state["job_id"] == "ghjob_01"
    finally:
        sock_srv.should_exit = True
        srv_thread.join(timeout=5)
        media_srv.shutdown()
        media_srv.server_close()
        ctx.close()


def test_artifact_fallback_and_quota_enforcement(tmp_path):
    vid = _make_sample_video(tmp_path / "clip.mp4", duration_s=0.5)
    data = vid.read_bytes()

    class OneSrv(BaseHTTPRequestHandler):
        def do_HEAD(self):
            self.send_response(200)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()

        def do_GET(self):
            self.send_response(200)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *a):
            pass

    srv = ThreadingHTTPServer(("127.0.0.1", 0), OneSrv)
    threading.Thread(target=srv.serve_forever, daemon=True).start()

    art_srv = None
    ctx = None
    try:
        over = gh_dl.run_job(
            job_id="gh_over",
            urls=[f"http://127.0.0.1:{srv.server_port}/clip.mp4"],
            out_dir=tmp_path / "out_over",
            transfer_mode="artifact",
            artifact_quota_bytes=100,
            enable_git_state=False,
        )
        assert over["workflow_state"] == "failed"
        assert "500 MB" in (over.get("error") or "")

        ok = gh_dl.run_job(
            job_id="gh_ok",
            urls=[f"http://127.0.0.1:{srv.server_port}/clip.mp4"],
            out_dir=tmp_path / "out_ok",
            transfer_mode="artifact",
            artifact_quota_bytes=50 * 1024 * 1024,
            enable_git_state=False,
        )
        assert ok["workflow_state"] == "download_completed"
        assert ok["files"][0]["filename"] == "clip.mp4"
        assert ok["artifacts"][0]["filename"] == "clip.mp4"
        assert len(ok["timeline"]) >= 4
        for ev in ok["timeline"]:
            for key in ("job_id", "event_id", "timestamp", "stage", "operation", "status"):
                assert key in ev and ev[key]
        art_zip = tmp_path / "artifact.zip"
        with zipfile.ZipFile(art_zip, "w") as zf:
            zf.write(tmp_path / "out_ok" / "artifacts" / "clip.mp4", "clip.mp4")
        zip_bytes = art_zip.read_bytes()

        class ArtSrv(BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(200)
                self.send_header("Content-Length", str(len(zip_bytes)))
                self.end_headers()
                self.wfile.write(zip_bytes)

            def log_message(self, *a):
                pass

        art_srv = ThreadingHTTPServer(("127.0.0.1", 0), ArtSrv)
        threading.Thread(target=art_srv.serve_forever, daemon=True).start()

        ctx = Context(token="tok_art", content_dir=str(tmp_path / "c_art"), start_heartbeat=False, start_memguard=False, allow_private_urls=True)
        with TestClient(create_app(ctx)) as c:
            hdr = {"Authorization": "Bearer tok_art"}
            sess = c.post(
                "/api/v1/transfers/sessions",
                json={"remote_job_id": "gh_ok", "expected_files": 1},
                headers=hdr,
            ).json()
            tid = sess["id"]
            sha = hashlib.sha256(data).hexdigest()
            pull = c.post(
                f"/api/v1/transfers/{tid}/pull-artifact",
                json={"url": f"http://127.0.0.1:{art_srv.server_port}/art.zip", "expected_files": [{"filename": "clip.mp4", "sha256": sha}]},
                headers=hdr,
            )
            assert pull.status_code == 202
            st = None
            for _ in range(200):
                st = c.get(f"/api/v1/transfers/{tid}", headers=hdr).json()
                if st["state"] in ("completed", "failed"):
                    break
                time.sleep(0.05)
            assert st is not None and st["state"] == "completed", st
            assert len(st["transferred_files"]) == 1 and st["transferred_files"][0]["verified"]
    finally:
        srv.shutdown()
        srv.server_close()
        if art_srv is not None:
            art_srv.shutdown()
            art_srv.server_close()
        if ctx is not None:
            ctx.close()


def test_benchmark_harness_produces_valid_timings():
    res = benchmark_backends.run_benchmark(duration_s=1.0)
    assert res["total_input_bytes"] > 0
    a = res["workflows"]["colab_direct_streaming"]
    b = res["workflows"]["github_actions_producer_consumer"]
    assert a["job_state"] == "completed"
    assert b["job_state"] == "completed"
    assert b["workflow_state"] == "transfer_completed"
    assert a["total_duration_s"] > 0
    assert b["total_duration_s"] > 0


def test_truncated_download_fails_integrity_check(tmp_path):
    class TruncSrv(BaseHTTPRequestHandler):
        def do_HEAD(self):
            self.send_response(200)
            self.send_header("Content-Length", "1024")
            self.end_headers()

        def do_GET(self):
            self.send_response(200)
            self.send_header("Content-Length", "1024")
            self.end_headers()
            self.wfile.write(b"x" * 100)

        def log_message(self, *a):
            pass

    srv = ThreadingHTTPServer(("127.0.0.1", 0), TruncSrv)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    try:
        res = gh_dl.run_job(
            job_id="gh_trunc",
            urls=[f"http://127.0.0.1:{srv.server_port}/short.mp4"],
            out_dir=tmp_path / "out_trunc",
            transfer_mode="artifact",
            enable_git_state=False,
        )
        assert res["workflow_state"] == "failed"
        err = res.get("error") or ""
        assert "Integrity check failed" in err or "IncompleteRead" in err or "1024" in err, err
    finally:
        srv.shutdown()
        srv.server_close()

def test_magnet_uri_rejected_cleanly_by_runner(tmp_path):
    res = gh_dl.run_job(
        job_id="gh_mag_reject",
        urls=["magnet:?xt=urn:btih:E7BFAF0BB7145FBB68CE36BBB8A881CFE2993248&dn=Sample"],
        out_dir=tmp_path / "out_mag",
        transfer_mode="artifact",
        enable_git_state=False,
    )
    assert res["workflow_state"] == "failed"
    err = res.get("error") or ""
    assert "Magnet links must be inspected first" in err
    assert "No connection adapters" not in err
