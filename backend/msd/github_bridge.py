"""In-memory Colab <-> GitHub Actions bridge.

When the user explicitly connects a GitHub PAT in Android Settings and pairs Colab,
Colab receives the token in RAM only (never written to disk, never logged, registered
with ctx.bus.add_secret), dispatches GitHub Actions workflows directly, polls live
progress via ETag, fetches finished artifacts directly into Colab (never forwarding
the PAT to Azure Blob SAS redirects), verifies SHA-256, deletes ephemeral artifacts,
and hands files immediately to the existing processing pipeline.
"""
from __future__ import annotations

import base64
import json
import re
import threading
import time
from urllib.parse import urlparse
from uuid import uuid4

import requests

from .errors import ApiError

DEFAULT_API_BASE = "https://api.github.com"
WORKFLOW_FILE = "msd-remote-download.yml"
TOKEN_RE = re.compile(r"\b(?:github_pat_[A-Za-z0-9_]{20,}|gh[pousr]_[A-Za-z0-9_]{20,})\b")
POLL_INTERVAL_S = 4.0


def is_magnet_uri(raw: str | None) -> bool:
    return (raw or "").strip().lower().startswith("magnet:?")


def _is_torrent_url(raw: str | None) -> bool:
    u = (raw or "").strip()
    if is_magnet_uri(u):
        return False
    p = urlparse(u)
    return p.path.lower().endswith(".torrent")


def _scrub(text: str | None, secret: str | None = None) -> str:
    out = str(text or "")
    if secret and len(secret) >= 4:
        out = out.replace(secret, "***")
    return TOKEN_RE.sub("[redacted-token]", out)


class GitHubActionsBridge:
    def __init__(self, ctx, api_base: str = DEFAULT_API_BASE, poll_interval_s: float = POLL_INTERVAL_S):
        self.ctx = ctx
        self.api_base = api_base.rstrip("/")
        self.poll_interval_s = max(0.05, float(poll_interval_s))
        self.lock = threading.RLock()
        self._pat: str | None = None
        self._owner: str | None = None
        self._repo: str | None = None
        self._default_branch: str = "main"
        self._username: str | None = None
        self._repo_full_name: str | None = None
        self._watchers: dict[str, threading.Thread] = {}
        self._cancels: dict[str, threading.Event] = {}
        self._jobs: dict[str, dict] = {}
        self._closed = threading.Event()

    def close(self):
        self._closed.set()
        with self.lock:
            for ev in self._cancels.values():
                ev.set()
            watchers = list(self._watchers.values())
            self._pat = None
        for t in watchers:
            t.join(timeout=2)

    def _headers(self, pat: str, extra: dict | None = None) -> dict[str, str]:
        h = {
            "Authorization": f"Bearer {pat}",
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
            "User-Agent": "MotionSalt-Downscaler-Colab/1.0",
        }
        if extra:
            h.update(extra)
        return h

    def _parse_err(self, resp: requests.Response, pat: str) -> str:
        msg = f"GitHub API HTTP {resp.status_code}"
        try:
            body = resp.json()
            if isinstance(body, dict) and body.get("message"):
                msg = str(body["message"])
        except Exception:
            pass
        return _scrub(msg, pat)

    def configure(self, *, pat: str, owner: str, repo: str, default_branch: str = "main") -> dict:
        clean_pat = (pat or "").strip()
        clean_owner = (owner or "").strip()
        clean_repo = (repo or "").strip()
        clean_branch = (default_branch or "main").strip() or "main"
        if not clean_pat:
            raise ApiError(400, "missing_pat", "GitHub Personal Access Token is required.")
        if not clean_owner or not clean_repo:
            raise ApiError(400, "missing_repo", "GitHub owner and repository name are required.")

        # Register immediately so no error or log line can ever leak this token.
        self.ctx.bus.add_secret(clean_pat)

        try:
            user_r = requests.get(f"{self.api_base}/user", headers=self._headers(clean_pat), timeout=15)
        except requests.RequestException as exc:
            raise ApiError(502, "github_unreachable", _scrub(f"Cannot reach GitHub API: {exc}", clean_pat))
        if user_r.status_code == 401:
            raise ApiError(401, "github_auth_failed", "GitHub rejected the PAT. Check that it is valid and not expired.")
        if user_r.status_code >= 400:
            raise ApiError(502, "github_error", self._parse_err(user_r, clean_pat))
        login = str((user_r.json() or {}).get("login") or clean_owner)

        full_name = f"{clean_owner}/{clean_repo}"
        try:
            repo_r = requests.get(f"{self.api_base}/repos/{full_name}", headers=self._headers(clean_pat), timeout=15)
        except requests.RequestException as exc:
            raise ApiError(502, "github_unreachable", _scrub(f"Cannot reach GitHub repository: {exc}", clean_pat))
        if repo_r.status_code == 404:
            raise ApiError(404, "github_repo_missing", f"Repository '{full_name}' was not found. Re-connect in Settings to create it.")
        if repo_r.status_code >= 400:
            raise ApiError(403 if repo_r.status_code == 403 else 502, "github_repo_error", self._parse_err(repo_r, clean_pat))
        repo_obj = repo_r.json() or {}
        perms = repo_obj.get("permissions") or {}
        if perms and not perms.get("push", False):
            raise ApiError(403, "github_permissions", f"PAT lacks write access to '{full_name}'.")
        resolved_branch = str(repo_obj.get("default_branch") or clean_branch)

        with self.lock:
            self._pat = clean_pat
            self._owner = clean_owner
            self._repo = clean_repo
            self._default_branch = resolved_branch
            self._username = login
            self._repo_full_name = str(repo_obj.get("full_name") or full_name)

        self.ctx.alog.info(f"GitHub Actions bridge configured for {self._repo_full_name} (in-memory only).")
        return self.status()

    def disconnect(self) -> dict:
        with self.lock:
            self._pat = None
            self._owner = None
            self._repo = None
            self._username = None
            self._repo_full_name = None
        self.ctx.alog.info("GitHub Actions bridge disconnected; token wiped from Colab memory.")
        return self.status()

    def status(self) -> dict:
        with self.lock:
            jobs = [dict(j) for j in reversed(list(self._jobs.values()))]
            return {
                "connected": bool(self._pat and self._owner and self._repo),
                "username": self._username,
                "owner": self._owner,
                "repo": self._repo,
                "repo_full_name": self._repo_full_name,
                "default_branch": self._default_branch,
                "active_jobs": sum(1 for j in jobs if j.get("workflow_state") not in ("transfer_completed", "failed", "cancelled")),
                "jobs": jobs[:20],
            }

    def _require_conn(self) -> tuple[str, str, str, str]:
        with self.lock:
            if not self._pat or not self._owner or not self._repo:
                raise ApiError(400, "github_not_connected", "GitHub Actions is not configured on Colab yet. Connect your PAT in Settings.")
            return self._pat, self._owner, self._repo, self._default_branch

    def dispatch(
        self,
        *,
        urls: list[str],
        torrent: dict | None = None,
        expected_videos: int = 0,
        colab_url: str | None = None,
        transfer_mode: str = "auto",
        connections: int = 4,
        auto_process: dict | None = None,
        job_id: str | None = None,
    ) -> dict:
        clean_urls = [str(u).strip() for u in (urls or []) if str(u).strip()]
        if torrent is None and not clean_urls:
            raise ApiError(400, "empty_urls", "Provide at least one direct HTTP(S) or Google Drive link.")
        if any(is_magnet_uri(u) for u in clean_urls):
            raise ApiError(
                400,
                "torrent_needs_inspection",
                "Magnet links must be inspected first so you can select which videos to download. Use the Magnet tab to list files.",
            )
        if any(_is_torrent_url(u) for u in clean_urls):
            raise ApiError(
                400,
                "torrent_needs_inspection",
                ".torrent files must be inspected first so you can select videos before downloading.",
            )
        for u in clean_urls:
            if urlparse(u).scheme.lower() not in ("http", "https"):
                raise ApiError(400, "unsupported_url_scheme", f"Unsupported link scheme for GitHub Actions downloader: {urlparse(u).scheme or 'unknown'}.")

        pat, owner, repo, branch = self._require_conn()
        jid = (job_id or f"gh_{uuid4().hex[:10]}").strip()
        conns = max(1, min(8, int(connections or 4)))

        effective_colab_url = (colab_url or "").strip().rstrip("/") or None
        mode = (transfer_mode or "auto").strip().lower()
        if mode not in ("auto", "direct_colab", "artifact"):
            mode = "auto"

        if torrent is not None and (not effective_colab_url or urlparse(effective_colab_url).scheme != "https"):
            raise ApiError(400, "github_torrent_requires_tunnel", "GitHub torrent downloads require an active HTTPS Colab tunnel for handoff.")
        sess = self.ctx.transfers.create_session(
            remote_job_id=jid,
            expected_files=expected_videos if torrent is not None else len(clean_urls),
            torrent=torrent,
            auto_process=auto_process,
            source_type="github_actions",
        )
        tid = sess["id"]
        xfer_token = sess["transfer_token"]

        inputs = {
            "job_id": jid,
            "urls_json": json.dumps(clean_urls),
            "transfer_id": tid if effective_colab_url else "",
            "colab_url": effective_colab_url or "",
            "transfer_token": xfer_token if effective_colab_url else "",
            "transfer_mode": mode if effective_colab_url else "artifact",
            "connections": str(conns),
        }

        if torrent is not None:
            inputs["torrent_selection"] = "true"

        try:
            disp_r = requests.post(
                f"{self.api_base}/repos/{owner}/{repo}/actions/workflows/{WORKFLOW_FILE}/dispatches",
                json={"ref": branch, "inputs": inputs},
                headers=self._headers(pat),
                timeout=20,
            )
        except requests.RequestException as exc:
            self.ctx.transfers.finish(tid, success=False, error=_scrub(str(exc), pat))
            raise ApiError(502, "github_dispatch_failed", _scrub(f"Failed to trigger GitHub Actions workflow: {exc}", pat))
        if disp_r.status_code not in (200, 201, 204):
            err = self._parse_err(disp_r, pat)
            self.ctx.transfers.finish(tid, success=False, error=err)
            raise ApiError(502, "github_dispatch_failed", f"GitHub Actions dispatch rejected: {err}")

        run_id = None if torrent is not None else self._find_run_id(pat, owner, repo, jid)
        now = time.time()
        record = {
            "job_id": jid,
            "owner": owner,
            "repo": repo,
            "default_branch": branch,
            "run_id": run_id,
            "transfer_id": tid,
            "batch_id": sess.get("batch_id"),
            "colab_job_id": sess.get("job_id"),
            "urls": clean_urls,
            "transfer_mode": inputs["transfer_mode"],
            "workflow_state": "waiting_for_runner",
            "current_operation": "Workflow dispatched from Colab — waiting for GitHub runner.",
            "error": None,
            "artifacts_cleaned": False,
            "created_at": now,
            "updated_at": now,
        }
        cancel_ev = threading.Event()
        with self.lock:
            self._jobs[jid] = record
            self._cancels[jid] = cancel_ev
        self.ctx.alog.info(f"Colab dispatched GitHub Actions job {jid} ({expected_videos if torrent is not None else len(clean_urls)} video source(s)).")

        wt = threading.Thread(
            target=self._watch_job,
            args=(jid, pat, owner, repo, tid, run_id, cancel_ev),
            daemon=True,
            name=f"msd-gh-watch-{jid}",
        )
        with self.lock:
            self._watchers[jid] = wt
        wt.start()
        return dict(record)

    def _find_run_id(self, pat: str, owner: str, repo: str, job_id: str) -> int | None:
        # Best-effort lookup of the newly triggered workflow run.
        for _ in range(3):
            try:
                r = requests.get(
                    f"{self.api_base}/repos/{owner}/{repo}/actions/workflows/{WORKFLOW_FILE}/runs?per_page=10",
                    headers=self._headers(pat),
                    timeout=15,
                )
                if r.status_code in range(200, 300):
                    runs = (r.json() or {}).get("workflow_runs") or []
                    for run in runs:
                        name = str(run.get("display_title") or run.get("name") or "")
                        if name == f"MotionSalt download {job_id}":
                            return int(run["id"])
            except Exception:
                pass
            time.sleep(0.25)
        return None

    def cancel(self, job_id: str) -> dict:
        with self.lock:
            rec = self._jobs.get(job_id)
            if not rec:
                raise ApiError(404, "github_job_not_found", f"GitHub job '{job_id}' not found.")
            ev = self._cancels.get(job_id)
            if ev:
                ev.set()
            pat = self._pat
            owner = rec["owner"]
            repo = rec["repo"]
            run_id = rec.get("run_id")
            tid = rec.get("transfer_id")
            rec["workflow_state"] = "cancelled"
            rec["current_operation"] = "Cancelled by user."
            rec["updated_at"] = time.time()

        if pat and run_id:
            try:
                requests.post(
                    f"{self.api_base}/repos/{owner}/{repo}/actions/runs/{run_id}/cancel",
                    headers=self._headers(pat),
                    timeout=15,
                )
            except requests.RequestException:
                pass
        if tid:
            try:
                self.ctx.transfers.cancel(tid)
            except Exception:
                pass
        self.ctx.alog.warning(f"Cancelled GitHub Actions job {job_id}.")
        return dict(rec)

    def _watch_job(
        self,
        job_id: str,
        pat: str,
        owner: str,
        repo: str,
        tid: str,
        run_id: int | None,
        cancel_ev: threading.Event,
    ):
        etag: str | None = None
        pulled_artifacts = False
        while not self._closed.is_set() and not cancel_ev.is_set():
            try:
                wf_st = None
                if run_id is None:
                    run_id = self._find_run_id(pat, owner, repo, job_id)
                    if run_id is not None:
                        with self.lock:
                            if job_id in self._jobs:
                                self._jobs[job_id]["run_id"] = run_id

                # 1) Poll compact live progress JSON with ETag
                extra = {"If-None-Match": etag} if etag else None
                st_r = requests.get(
                    f"{self.api_base}/repos/{owner}/{repo}/contents/state.json?ref=msd-state/{job_id}",
                    headers=self._headers(pat, extra),
                    timeout=15,
                )
                if st_r.status_code == 200:
                    etag = st_r.headers.get("ETag") or etag
                    obj = st_r.json() or {}
                    enc = str(obj.get("content") or "").replace("\n", "").replace("\r", "")
                    if enc:
                        snap = json.loads(base64.b64decode(enc).decode("utf-8"))
                        self.ctx.transfers.ingest_event(tid, snap)
                        wf_state = str(snap.get("workflow_state") or "")
                        with self.lock:
                            if job_id in self._jobs and not cancel_ev.is_set():
                                self._jobs[job_id]["workflow_state"] = wf_state
                                self._jobs[job_id]["current_operation"] = snap.get("current_operation")
                                self._jobs[job_id]["error"] = snap.get("error")
                                self._jobs[job_id]["updated_at"] = time.time()

                        if wf_state == "download_completed" and not pulled_artifacts:
                            artifacts_meta = snap.get("artifacts") or []
                            if artifacts_meta:
                                pulled_artifacts = True
                                ok = self._pull_and_cleanup_artifacts(pat, owner, repo, job_id, run_id, tid, artifacts_meta, cancel_ev)
                                if ok:
                                    self._cleanup_state_branch(pat, owner, repo, job_id)
                                return

                        if wf_state in ("transfer_completed", "failed", "cancelled"):
                            if wf_state == "transfer_completed":
                                self.ctx.transfers.finish(tid, success=True)
                            elif wf_state == "failed":
                                self.ctx.transfers.finish(tid, success=False, error=snap.get("error") or "Remote download failed.")
                            else:
                                self.ctx.transfers.finish(tid, success=False, cancelled=True)
                            self._cleanup_state_branch(pat, owner, repo, job_id)
                            return

                # 2) If state.json is missing or unchanged, check workflow run status directly
                elif run_id is not None and st_r.status_code in (304, 404):
                    rr = requests.get(
                        f"{self.api_base}/repos/{owner}/{repo}/actions/runs/{run_id}",
                        headers=self._headers(pat),
                        timeout=15,
                    )
                    if rr.status_code == 200:
                        robj = rr.json() or {}
                        rstatus = str(robj.get("status") or "")
                        rconc = robj.get("conclusion")
                        if rstatus == "completed":
                            if rconc == "cancelled":
                                with self.lock:
                                    if job_id in self._jobs:
                                        self._jobs[job_id]["workflow_state"] = "cancelled"
                                        self._jobs[job_id]["current_operation"] = "Workflow cancelled on GitHub."
                                self.ctx.transfers.finish(tid, success=False, cancelled=True)
                                return
                            if rconc != "success":
                                msg = f"GitHub Actions run ended with status: {rconc or 'failure'}."
                                with self.lock:
                                    if job_id in self._jobs:
                                        self._jobs[job_id]["workflow_state"] = "failed"
                                        self._jobs[job_id]["current_operation"] = msg
                                        self._jobs[job_id]["error"] = msg
                                self.ctx.transfers.finish(tid, success=False, error=msg)
                                return
                        elif st_r.status_code == 404:
                            wf_st = "runner_initializing" if rstatus == "in_progress" else "waiting_for_runner"
                            op = "Runner allocated — initializing download environment." if wf_st == "runner_initializing" else "Waiting for GitHub runner."
                            with self.lock:
                                if job_id in self._jobs and not cancel_ev.is_set():
                                    self._jobs[job_id]["workflow_state"] = wf_st
                                    self._jobs[job_id]["current_operation"] = op
                if wf_st is not None and not cancel_ev.is_set():
                    self.ctx.transfers.ingest_event(tid, {"workflow_state": wf_st, "stage": wf_st, "current_operation": op})
            except Exception as exc:
                self.ctx.alog.warning(_scrub(f"GitHub bridge poll error for {job_id}: {exc}", pat))

            cancel_ev.wait(self.poll_interval_s)

    def _pull_and_cleanup_artifacts(
        self,
        pat: str,
        owner: str,
        repo: str,
        job_id: str,
        run_id: int | None,
        tid: str,
        expected_files: list[dict],
        cancel_ev: threading.Event,
    ) -> bool:
        path = f"/repos/{owner}/{repo}/actions/runs/{run_id}/artifacts" if run_id else f"/repos/{owner}/{repo}/actions/artifacts"
        try:
            r = requests.get(f"{self.api_base}{path}", headers=self._headers(pat), timeout=20)
            if r.status_code != 200:
                msg = f"Failed to list GitHub artifacts: {self._parse_err(r, pat)}"
                self.ctx.transfers.finish(tid, success=False, error=msg)
                return False
            arts = [
                a for a in ((r.json() or {}).get("artifacts") or [])
                if not a.get("expired") and str(a.get("name") or "").startswith(f"msd-job-{job_id}")
            ]
            if not arts:
                msg = "GitHub finished downloading, but no staged artifact was found."
                self.ctx.transfers.finish(tid, success=False, error=msg)
                return False
            art = arts[0]
            aid = int(art["id"])
            # Capture temporary signed download URL without following redirect so PAT is never sent downstream.
            dl_r = requests.get(
                f"{self.api_base}/repos/{owner}/{repo}/actions/artifacts/{aid}/zip",
                headers=self._headers(pat),
                allow_redirects=False,
                timeout=20,
            )
            loc = dl_r.headers.get("Location")
            dl_r.close()
            if dl_r.status_code not in (301, 302, 303, 307, 308) or not loc:
                msg = f"Could not resolve temporary artifact download link (HTTP {dl_r.status_code})."
                self.ctx.transfers.finish(tid, success=False, error=msg)
                return False

            with self.lock:
                if job_id in self._jobs:
                    self._jobs[job_id]["workflow_state"] = "transferring_to_colab"
                    self._jobs[job_id]["current_operation"] = "Fetching artifact directly from GitHub Actions into Colab."
            self.ctx.transfers.start_artifact_pull(tid, loc, expected_files=expected_files)

            while not self._closed.is_set() and not cancel_ev.is_set():
                st = self.ctx.transfers.get(tid)
                if st.get("state") in ("completed", "failed", "cancelled"):
                    if st.get("state") == "completed":
                        try:
                            requests.delete(
                                f"{self.api_base}/repos/{owner}/{repo}/actions/artifacts/{aid}",
                                headers=self._headers(pat),
                                timeout=15,
                            )
                        except requests.RequestException:
                            pass
                        with self.lock:
                            if job_id in self._jobs:
                                self._jobs[job_id]["workflow_state"] = "transfer_completed"
                                self._jobs[job_id]["current_operation"] = "Files fetched from GitHub Actions, verified, and queued on Colab."
                                self._jobs[job_id]["artifacts_cleaned"] = True
                                self._jobs[job_id]["updated_at"] = time.time()
                        return True
                    with self.lock:
                        if job_id in self._jobs:
                            self._jobs[job_id]["workflow_state"] = "failed" if st.get("state") == "failed" else "cancelled"
                            self._jobs[job_id]["error"] = st.get("error")
                            self._jobs[job_id]["updated_at"] = time.time()
                    return False
                cancel_ev.wait(0.25)
            return False
        except Exception as exc:
            msg = _scrub(f"Artifact handoff failed: {exc}", pat)
            self.ctx.transfers.finish(tid, success=False, error=msg)
            return False

    def _cleanup_state_branch(self, pat: str, owner: str, repo: str, job_id: str):
        try:
            requests.delete(
                f"{self.api_base}/repos/{owner}/{repo}/git/refs/heads/msd-state/{job_id}",
                headers=self._headers(pat),
                timeout=15,
            )
        except requests.RequestException:
            pass
