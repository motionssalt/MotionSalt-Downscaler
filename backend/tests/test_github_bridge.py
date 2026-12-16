"""Integration tests for Colab <-> GitHub Actions direct bridge (in-memory PAT, magnet guard, artifact fetch)."""
from __future__ import annotations

import base64
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import io
import json
import subprocess
import threading
import time
import zipfile

from fastapi.testclient import TestClient

from msd.context import Context
from msd.github_bridge import GitHubActionsBridge
from msd.server import create_app


FAKE_PAT = "github_pat_FAKE_COLAB_BRIDGE_TEST_000000000000"


def _make_mock_github_server(artifact_zip_bytes: bytes, sas_url_holder: dict):
    state = {
        "dispatched": [],
        "cancelled_runs": [],
        "deleted_artifacts": [],
        "deleted_refs": [],
        "sas_saw_auth": False,
        "state_json": None,
        "etag": '"etag-v1"',
        "run_status": "queued",
        "run_conclusion": None,
    }

    class Handler(BaseHTTPRequestHandler):
        def _send_json(self, code: int, obj: dict, headers: dict | None = None):
            raw = json.dumps(obj).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            if headers:
                for k, v in headers.items():
                    self.send_header(k, v)
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self):
            if self.path == "/sas/artifact.zip":
                if self.headers.get("Authorization"):
                    state["sas_saw_auth"] = True
                self.send_response(200)
                self.send_header("Content-Type", "application/zip")
                self.send_header("Content-Length", str(len(artifact_zip_bytes)))
                self.end_headers()
                self.wfile.write(artifact_zip_bytes)
                return

            if self.headers.get("Authorization") != f"Bearer {FAKE_PAT}":
                self._send_json(401, {"message": "Bad credentials"})
                return

            if self.path == "/user":
                self._send_json(200, {"login": "vtester"})
                return
            if self.path == "/repos/vtester/dl-repo":
                self._send_json(200, {
                    "full_name": "vtester/dl-repo",
                    "default_branch": "main",
                    "permissions": {"push": True, "pull": True},
                })
                return
            if "/actions/workflows/" in self.path and "/runs" in self.path:
                self._send_json(200, {"workflow_runs": [{"id": 777, "display_title": "MotionSalt download " + (state["dispatched"][-1]["inputs"]["job_id"] if state["dispatched"] else "other")}]})
                return
            if self.path == "/repos/vtester/dl-repo/actions/runs/777":
                self._send_json(200, {"id": 777, "status": state["run_status"], "conclusion": state["run_conclusion"]})
                return
            if self.path.startswith("/repos/vtester/dl-repo/contents/state.json?ref=msd-state/"):
                if state["state_json"] is None:
                    self._send_json(404, {"message": "Not Found"})
                    return
                if self.headers.get("If-None-Match") == state["etag"]:
                    self.send_response(304)
                    self.end_headers()
                    return
                enc = base64.b64encode(json.dumps(state["state_json"]).encode("utf-8")).decode("ascii")
                self._send_json(200, {"content": enc}, headers={"ETag": state["etag"]})
                return
            if self.path.startswith("/repos/vtester/dl-repo/actions/runs/777/artifacts"):
                jid = state["dispatched"][-1]["inputs"]["job_id"] if state["dispatched"] else "j"
                self._send_json(200, {"artifacts": [{"id": 55, "name": f"msd-job-{jid}", "expired": False}]})
                return
            if self.path == "/repos/vtester/dl-repo/actions/artifacts/55/zip":
                self.send_response(302)
                self.send_header("Location", sas_url_holder["url"])
                self.end_headers()
                return
            self._send_json(404, {"message": f"Unhandled GET {self.path}"})

        def do_POST(self):
            if self.headers.get("Authorization") != f"Bearer {FAKE_PAT}":
                self._send_json(401, {"message": "Bad credentials"})
                return
            length = int(self.headers.get("Content-Length") or "0")
            body = json.loads(self.rfile.read(length).decode("utf-8")) if length else {}
            if self.path.endswith("/dispatches"):
                state["dispatched"].append(body)
                self.send_response(204)
                self.end_headers()
                return
            if self.path == "/repos/vtester/dl-repo/actions/runs/777/cancel":
                state["cancelled_runs"].append(777)
                self.send_response(202)
                self.end_headers()
                return
            self._send_json(404, {"message": f"Unhandled POST {self.path}"})

        def do_DELETE(self):
            if self.headers.get("Authorization") != f"Bearer {FAKE_PAT}":
                self._send_json(401, {"message": "Bad credentials"})
                return
            if self.path == "/repos/vtester/dl-repo/actions/artifacts/55":
                state["deleted_artifacts"].append(55)
                self.send_response(204)
                self.end_headers()
                return
            if self.path.startswith("/repos/vtester/dl-repo/git/refs/heads/msd-state/"):
                state["deleted_refs"].append(self.path)
                self.send_response(204)
                self.end_headers()
                return
            self._send_json(404, {"message": f"Unhandled DELETE {self.path}"})

        def log_message(self, *a):
            pass

    srv = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    sas_url_holder["url"] = f"http://127.0.0.1:{srv.server_port}/sas/artifact.zip"
    return srv, state


def _zip_bytes(filename: str, payload: bytes) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        zf.writestr(filename, payload)
    return buf.getvalue()


def test_colab_github_bridge_configure_dispatch_pull_and_cleanup(tmp_path):
    vid_path = tmp_path / "clip.mp4"
    subprocess.run(
        ["ffmpeg", "-y", "-f", "lavfi", "-i", "testsrc=size=160x120:rate=10:duration=0.4",
         "-f", "lavfi", "-i", "sine=frequency=440:duration=0.4",
         "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", str(vid_path)],
        check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    media = vid_path.read_bytes()
    sha = hashlib.sha256(media).hexdigest()
    art_zip = _zip_bytes("clip.mp4", media)
    sas_holder: dict = {}
    gh_srv, gh_state = _make_mock_github_server(art_zip, sas_holder)

    ctx = Context(token="tok_br", content_dir=str(tmp_path / "c"), start_heartbeat=False, start_memguard=False, allow_private_urls=True)
    ctx.github.close()
    ctx.github = GitHubActionsBridge(ctx, api_base=f"http://127.0.0.1:{gh_srv.server_port}", poll_interval_s=0.05)

    try:
        with TestClient(create_app(ctx)) as c:
            hdr = {"Authorization": "Bearer tok_br"}

            # Configure in memory; PAT must never appear in response
            r_cfg = c.post(
                "/api/v1/github/configure",
                json={"pat": FAKE_PAT, "owner": "vtester", "repo": "dl-repo", "default_branch": "main"},
                headers=hdr,
            )
            assert r_cfg.status_code == 200, r_cfg.text
            assert FAKE_PAT not in r_cfg.text
            assert r_cfg.json()["connected"] is True

            # Magnet links must be rejected immediately (never sent to requests.get!)
            r_mag = c.post(
                "/api/v1/github/dispatch",
                json={"urls": ["magnet:?xt=urn:btih:E7BFAF0BB7145FBB68CE36BBB8A881CFE2993248"]},
                headers=hdr,
            )
            assert r_mag.status_code == 400
            assert r_mag.json()["error"]["code"] == "torrent_needs_inspection"
            assert not gh_state["dispatched"]

            # Dispatch direct HTTP link from Colab -> GitHub Actions
            r_disp = c.post(
                "/api/v1/github/dispatch",
                json={"urls": ["https://example.com/clip.mp4"], "job_id": "gh_br01"},
                headers=hdr,
            )
            assert r_disp.status_code == 202, r_disp.text
            assert len(gh_state["dispatched"]) == 1
            tid = r_disp.json()["transfer_id"]

            # Simulate GitHub runner completing download and staging ephemeral artifact
            gh_state["state_json"] = {
                "job_id": "gh_br01",
                "workflow_state": "download_completed",
                "stage": "completion",
                "current_operation": "Artifact ready",
                "artifacts": [{"filename": "clip.mp4", "sha256": sha}],
                "files": [],
            }

            # Wait for Colab watcher to pull artifact directly, verify SHA-256, and clean up GitHub artifact + ref
            done = False
            for _ in range(120):
                st = c.get(f"/api/v1/transfers/{tid}", headers=hdr).json()
                if st["state"] == "completed" and 55 in gh_state["deleted_artifacts"]:
                    done = True
                    break
                time.sleep(0.05)

            assert done, f"Colab bridge did not finish pull+cleanup; state={c.get(f'/api/v1/transfers/{tid}', headers=hdr).json()}"
            assert gh_state["sas_saw_auth"] is False, "PAT must NEVER be forwarded to Azure Blob SAS redirect!"
            assert len(gh_state["deleted_refs"]) == 1

            # Disconnect wipes PAT from Colab RAM
            r_del = c.delete("/api/v1/github/configure", headers=hdr)
            assert r_del.status_code == 200
            assert r_del.json()["connected"] is False
    finally:
        ctx.close()
        gh_srv.shutdown()
        gh_srv.server_close()


def test_colab_github_bridge_cancel(tmp_path):
    sas_holder: dict = {}
    gh_srv, gh_state = _make_mock_github_server(b"", sas_holder)
    ctx = Context(token="tok_bc", content_dir=str(tmp_path / "c2"), start_heartbeat=False, start_memguard=False, allow_private_urls=True)
    ctx.github.close()
    ctx.github = GitHubActionsBridge(ctx, api_base=f"http://127.0.0.1:{gh_srv.server_port}", poll_interval_s=0.2)
    try:
        with TestClient(create_app(ctx)) as c:
            hdr = {"Authorization": "Bearer tok_bc"}
            c.post("/api/v1/github/configure", json={"pat": FAKE_PAT, "owner": "vtester", "repo": "dl-repo"}, headers=hdr)
            r_disp = c.post("/api/v1/github/dispatch", json={"urls": ["https://example.com/a.mp4"], "job_id": "gh_cancel1"}, headers=hdr)
            assert r_disp.status_code == 202
            r_can = c.post("/api/v1/github/cancel/gh_cancel1", headers=hdr)
            assert r_can.status_code == 200
            assert r_can.json()["workflow_state"] == "cancelled"
            assert 777 in gh_state["cancelled_runs"]
    finally:
        ctx.close()
        gh_srv.shutdown()
        gh_srv.server_close()
