#!/usr/bin/env python3
"""MotionSalt Downscaler — GitHub Actions remote downloader with structured live progress broadcasting."""
from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import base64
import hashlib
import html as html_lib
import json
import os
from pathlib import Path, PurePosixPath
import queue
import re
import shutil
import subprocess
import tempfile
import threading
import time
from urllib.parse import parse_qs, unquote, urljoin, urlparse
from uuid import uuid4

import requests

# Free private repos have a 500 MB total artifact storage quota; keep safe headroom.
DEFAULT_ARTIFACT_QUOTA_BYTES = 450 * 1024 * 1024
DL_CHUNK_BYTES = 256 * 1024
UPLOAD_CHUNK_BYTES = 8 * 1024 * 1024
USER_AGENT = "MotionSalt-Downscaler-GHRunner/1.0"
GDRIVE_CONFIRM_RE = re.compile(r'href="(/uc\?export=download[^"]+)"')
GDRIVE_INPUT_RE = re.compile(r'<input[^>]+name="([^"]+)"[^>]+value="([^"]*)"')
GDRIVE_ACTION_RE = re.compile(r'<form[^>]+id="download-form"[^>]+action="([^"]+)"')
TOKEN_PATTERNS = re.compile(r"\b(?:github_pat_[A-Za-z0-9_]{20,}|gh[pousr]_[A-Za-z0-9_]{20,})\b")


def _utc_iso(ts: float | None = None) -> str:
    dt = datetime.fromtimestamp(ts if ts is not None else time.time(), tz=timezone.utc)
    return dt.isoformat(timespec="milliseconds").replace("+00:00", "Z")


def _scrub(text: str | None, secrets: list[str] | None = None) -> str:
    out = str(text or "")
    for s in secrets or ():
        if s and len(s) >= 6:
            out = out.replace(s, "***")
    return TOKEN_PATTERNS.sub("[redacted-token]", out)


def _safe_filename(raw: str | None, fallback: str) -> str:
    name = (raw or "").strip().replace("\\", "/").split("/")[-1]
    name = re.sub(r"[\x00-\x1f]+", "_", name)
    if not name or name in (".", ".."):
        return fallback
    return name[:180]


def _parse_content_disposition(hdr: str | None) -> str | None:
    if not hdr:
        return None
    m = re.search(r"filename\*=UTF-8''([^;]+)", hdr, re.I)
    if m:
        return unquote(m.group(1).strip().strip('"'))
    m = re.search(r'filename="?([^";]+)"?', hdr, re.I)
    if m:
        return unquote(m.group(1).strip())
    return None


def _gdrive_id(url: str) -> str | None:
    p = urlparse(url)
    host = (p.hostname or "").lower()
    if host not in ("drive.google.com", "drive.usercontent.google.com", "docs.google.com"):
        return None
    m = re.search(r"/file/d/([A-Za-z0-9_-]{10,})", p.path)
    if m:
        return m.group(1)
    q = parse_qs(p.query)
    if "id" in q and q["id"]:
        return q["id"][0]
    return None


def _open_download_stream(session: requests.Session, url: str, headers: dict | None = None, timeout=(20, 60)):
    scheme = (urlparse(url).scheme or "").lower()
    if scheme == "magnet":
        raise RuntimeError(
            "Magnet links cannot be fetched via HTTP. Open the Magnet tab to inspect metadata and select videos first."
        )
    if scheme not in ("http", "https"):
        raise RuntimeError(f"Unsupported URL scheme '{scheme or 'unknown'}'. Use direct http(s) or Google Drive links.")
    req_headers = {"User-Agent": USER_AGENT, **(headers or {})}
    gid = _gdrive_id(url)
    resp = session.get(url, headers=req_headers, stream=True, allow_redirects=True, timeout=timeout)
    if gid and "text/html" in (resp.headers.get("Content-Type") or "").lower():
        body = resp.text
        resp.close()
        form_m = GDRIVE_ACTION_RE.search(body)
        if form_m:
            action = html_lib.unescape(form_m.group(1))
            params = {k: html_lib.unescape(v) for k, v in GDRIVE_INPUT_RE.findall(body)}
            resp = session.get(action, params=params, headers=req_headers, stream=True, allow_redirects=True, timeout=timeout)
        else:
            href_m = GDRIVE_CONFIRM_RE.search(body)
            if href_m:
                next_url = urljoin("https://drive.google.com", html_lib.unescape(href_m.group(1)))
                resp = session.get(next_url, headers=req_headers, stream=True, allow_redirects=True, timeout=timeout)
            else:
                direct = f"https://drive.usercontent.google.com/download?id={gid}&export=download&confirm=t"
                resp = session.get(direct, headers=req_headers, stream=True, allow_redirects=True, timeout=timeout)
    return resp


class CancelRequested(Exception):
    pass


class GitStatePublisher:
    """Publishes compact live state JSON onto orphan branch refs/heads/msd-state/{job_id}."""

    def __init__(self, repo_dir: Path, job_id: str, remote_name: str = "origin", token: str | None = None):
        self.repo_dir = repo_dir
        self.job_id = job_id
        self.branch = f"msd-state/{job_id}"
        self.remote_name = remote_name
        self.token = token
        self.work_dir = Path(tempfile.mkdtemp(prefix="msd-state-"))
        self.enabled = False
        self._lock = threading.Lock()
        self._last_cancel_check = 0.0
        self._cancel_cached = False
        self._init_worktree()

    def _git(self, args: list[str], cwd: Path | None = None, check: bool = True) -> subprocess.CompletedProcess:
        env = dict(os.environ)
        env["GIT_TERMINAL_PROMPT"] = "0"
        return subprocess.run(
            ["git", *args],
            cwd=str(cwd or self.work_dir),
            env=env,
            text=True,
            capture_output=True,
            timeout=20,
            check=check,
        )

    def _remote_url(self) -> str | None:
        p = self._git(["remote", "get-url", self.remote_name], cwd=self.repo_dir, check=False)
        if p.returncode != 0:
            return None
        return p.stdout.strip()

    def _init_worktree(self):
        remote = self._remote_url()
        if not remote:
            return
        try:
            self._git(["init"], check=True)
            self._git(["config", "user.name", "MotionSalt Runner"], check=True)
            self._git(["config", "user.email", "runner@motionsalt.invalid"], check=True)
            self._git(["remote", "add", "origin", remote], check=True)
            if self.token:
                # Configure http.extraHeader locally in temp repo instead of embedding token in remote URL.
                import base64
                b64 = base64.b64encode(f"x-access-token:{self.token}".encode()).decode()
                self._git(["config", "http.https://github.com/.extraheader", f"AUTHORIZATION: basic {b64}"], check=True)
            self._git(["checkout", "--orphan", "state"], check=True)
            self.enabled = True
        except Exception:
            self.enabled = False

    def publish(self, state: dict):
        if not self.enabled:
            return
        with self._lock:
            try:
                (self.work_dir / "state.json").write_text(json.dumps(state, separators=(",", ":")), encoding="utf-8")
                self._git(["add", "state.json"], check=True)
                has_head = self._git(["rev-parse", "--verify", "HEAD"], check=False).returncode == 0
                if has_head:
                    self._git(["commit", "--amend", "--no-edit", "-q"], check=True)
                else:
                    self._git(["commit", "-m", f"msd-state {self.job_id}", "-q"], check=True)
                self._git(["push", "--force", "origin", f"HEAD:refs/heads/{self.branch}"], check=True)
            except Exception:
                pass

    def is_cancelled(self) -> bool:
        if not self.enabled:
            return False
        if self._cancel_cached:
            return True
        now = time.monotonic()
        if now - self._last_cancel_check < 4.0:
            return False
        self._last_cancel_check = now
        try:
            p = self._git(["ls-remote", "origin", f"refs/heads/msd-cancel/{self.job_id}"], check=False)
            self._cancel_cached = bool(p.returncode == 0 and p.stdout.strip())
            return self._cancel_cached
        except Exception:
            return False

    def close(self):
        shutil.rmtree(self.work_dir, ignore_errors=True)


class ProgressBroadcaster:
    """Structured telemetry state machine pushed to Colab relay + Git state branch + state.json."""

    def __init__(
        self,
        *,
        job_id: str,
        out_state_path: Path,
        colab_url: str | None = None,
        transfer_id: str | None = None,
        transfer_token: str | None = None,
        git_pub: GitStatePublisher | None = None,
    ):
        self.job_id = job_id
        self.out_state_path = out_state_path
        self.colab_url = (colab_url or "").rstrip("/")
        self.transfer_id = transfer_id or ""
        self.transfer_token = transfer_token or ""
        self.git_pub = git_pub
        self.lock = threading.RLock()
        self._flush_lock = threading.Lock()
        self.started_ts = time.time()
        self._last_colab_push = 0.0
        self._last_git_push = 0.0
        self._secrets = [s for s in (self.transfer_token, git_pub.token if git_pub else None) if s]
        self.state: dict = {
            "job_id": job_id,
            "transfer_id": transfer_id or None,
            "workflow_state": "runner_initializing",
            "stage": "initialization",
            "current_operation": "Runner allocated.",
            "overall_pct": 0.0,
            "download_speed_bps": None,
            "transfer_speed_bps": None,
            "downloaded_bytes": 0,
            "total_bytes": 0,
            "transferred_bytes": 0,
            "eta_s": None,
            "counts": {"completed": 0, "active": 0, "pending": 0, "failed": 0},
            "files": [],
            "artifacts": [],
            "timeline": [],
            "benchmarks": {
                "runner_started_at": self.started_ts,
                "init_done_at": None,
                "first_byte_at": None,
                "download_done_at": None,
                "transfer_done_at": None,
                "total_duration_s": None,
                "init_duration_s": None,
                "download_duration_s": None,
                "transfer_duration_s": None,
            },
            "error": None,
            "updated_at": _utc_iso(self.started_ts),
        }

    def emit(
        self,
        *,
        workflow_state: str | None = None,
        stage: str,
        operation: str,
        filename: str | None = None,
        progress_pct: float | None = None,
        downloaded_bytes: int | None = None,
        total_bytes: int | None = None,
        download_speed_bps: float | None = None,
        transfer_speed_bps: float | None = None,
        eta_s: float | None = None,
        status: str = "in_progress",
        error: str | None = None,
        milestone: bool = True,
    ):
        now = time.time()
        safe_op = _scrub(operation, self._secrets)
        safe_err = _scrub(error, self._secrets) if error else None
        ev = {
            "job_id": self.job_id,
            "event_id": uuid4().hex[:12],
            "timestamp": _utc_iso(now),
            "stage": stage,
            "operation": safe_op,
            "filename": filename,
            "progress_pct": round(float(progress_pct), 1) if progress_pct is not None else None,
            "downloaded_bytes": downloaded_bytes,
            "total_bytes": total_bytes,
            "download_speed_bps": round(float(download_speed_bps), 1) if download_speed_bps is not None else None,
            "transfer_speed_bps": round(float(transfer_speed_bps), 1) if transfer_speed_bps is not None else None,
            "eta_s": round(float(eta_s), 1) if eta_s is not None else None,
            "status": status,
            "error": safe_err,
            "milestone": milestone,
        }
        with self.lock:
            if workflow_state:
                self.state["workflow_state"] = workflow_state
            self.state["stage"] = stage
            self.state["current_operation"] = safe_op
            if safe_err:
                self.state["error"] = safe_err
            self.state["updated_at"] = ev["timestamp"]
            if milestone:
                tl = self.state["timeline"]
                tl.append(ev)
                if len(tl) > 120:
                    del tl[: len(tl) - 120]
            self._recompute_rollups()
            snap = json.loads(json.dumps(self.state))
        self._flush(snap, ev if milestone else None, force=milestone)

    def update_file(self, idx: int, **fields):
        with self.lock:
            frow = self.state["files"][idx]
            for k, v in fields.items():
                frow[k] = _scrub(v, self._secrets) if isinstance(v, str) and k == "error" else v
            self._recompute_rollups()
            self.state["updated_at"] = _utc_iso()
            snap = json.loads(json.dumps(self.state))
        self._flush(snap, None, force=False)

    def _recompute_rollups(self):
        files = self.state["files"]
        if not files:
            return
        total_bytes = sum(int(f.get("total_bytes") or 0) for f in files)
        dl_bytes = sum(int(f.get("downloaded_bytes") or 0) for f in files)
        xfer_bytes = sum(int(f.get("transferred_bytes") or 0) for f in files)
        active_dl_spd = sum(float(f.get("download_speed_bps") or 0.0) for f in files if f.get("download_status") == "downloading")
        active_xf_spd = sum(float(f.get("transfer_speed_bps") or 0.0) for f in files if f.get("transfer_status") == "transferring")
        completed = sum(1 for f in files if f.get("transfer_status") in ("completed", "artifact_ready") or (f.get("download_status") == "completed" and f.get("verification_status") == "completed" and not f.get("transfer_expected")))
        failed = sum(1 for f in files if f.get("download_status") == "failed" or f.get("verification_status") == "failed" or f.get("transfer_status") == "failed")
        pending = sum(1 for f in files if f.get("download_status") in ("waiting", "queued") and f.get("transfer_status") not in ("completed", "failed"))
        active = max(0, len(files) - completed - failed - pending)
        self.state["counts"] = {"completed": completed, "active": active, "pending": pending, "failed": failed}
        self.state["total_bytes"] = total_bytes
        self.state["downloaded_bytes"] = dl_bytes
        self.state["transferred_bytes"] = xfer_bytes
        self.state["download_speed_bps"] = round(active_dl_spd, 1) if active_dl_spd > 0 else None
        self.state["transfer_speed_bps"] = round(active_xf_spd, 1) if active_xf_spd > 0 else None

        # Overall weighted progress across download (70%) + verification/transfer (30%) per file
        pcts = []
        for f in files:
            dl_p = float(f.get("download_pct") or 0.0) / 100.0
            xf_p = float(f.get("transfer_pct") or 0.0) / 100.0
            ver_p = 1.0 if f.get("verification_status") == "completed" else 0.0
            pcts.append(0.65 * dl_p + 0.05 * ver_p + 0.30 * xf_p)
        self.state["overall_pct"] = round(min(100.0, 100.0 * sum(pcts) / len(files)), 1)

        rem_bytes = max(0, total_bytes - dl_bytes)
        if total_bytes > 0 and active_dl_spd > 1000 and rem_bytes > 0:
            self.state["eta_s"] = round(rem_bytes / active_dl_spd, 1)
        elif active_xf_spd > 1000 and total_bytes > xfer_bytes:
            self.state["eta_s"] = round((total_bytes - xfer_bytes) / active_xf_spd, 1)
        else:
            self.state["eta_s"] = None

    def flush_now(self):
        with self.lock:
            snap = json.loads(json.dumps(self.state))
        self._flush(snap, None, force=True)

    def _flush(self, snap: dict, event: dict | None, *, force: bool):
        with self._flush_lock:
            self._flush_locked(snap, event, force=force)

    def _flush_locked(self, snap: dict, event: dict | None, *, force: bool):
        self.out_state_path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.out_state_path.with_name(f".tmp.{self.out_state_path.name}.{threading.get_ident()}")
        tmp.write_text(json.dumps(snap, indent=2), encoding="utf-8")
        os.replace(tmp, self.out_state_path)

        now = time.monotonic()
        if self.colab_url and self.transfer_id and self.transfer_token:
            if force or (now - self._last_colab_push >= 1.5):
                self._last_colab_push = now
                payload = {
                    "workflow_state": snap["workflow_state"],
                    "stage": snap["stage"],
                    "current_operation": snap["current_operation"],
                    "overall_pct": snap["overall_pct"],
                    "download_speed_bps": snap["download_speed_bps"],
                    "transfer_speed_bps": snap["transfer_speed_bps"],
                    "downloaded_bytes": snap["downloaded_bytes"],
                    "total_bytes": snap["total_bytes"],
                    "transferred_bytes": snap["transferred_bytes"],
                    "eta_s": snap["eta_s"],
                    "files": snap["files"],
                    "benchmarks": snap["benchmarks"],
                    "error": snap["error"],
                }
                if event is not None:
                    payload["event"] = event
                try:
                    requests.post(
                        f"{self.colab_url}/api/v1/transfers/{self.transfer_id}/events",
                        json=payload,
                        headers={"Authorization": f"Bearer {self.transfer_token}"},
                        timeout=8,
                    )
                except requests.RequestException:
                    pass

        if self.git_pub and (force or (now - self._last_git_push >= 4.0)):
            self._last_git_push = now
            self.git_pub.publish(snap)


def _colab_chunked_upload(
    *,
    colab_url: str,
    transfer_id: str,
    transfer_token: str,
    file_path: Path,
    rel_path: str,
    sha256_hex: str,
    idx: int,
    broadcaster: ProgressBroadcaster,
    cancel_ev: threading.Event,
) -> dict:
    size_bytes = file_path.stat().st_size
    headers = {"Authorization": f"Bearer {transfer_token}"}
    init_res = requests.post(
        f"{colab_url}/api/v1/transfers/{transfer_id}/upload/init",
        json={"filename": file_path.name, "rel_path": rel_path, "size_bytes": size_bytes, "sha256": sha256_hex},
        headers=headers,
        timeout=20,
    )
    if init_res.status_code == 499:
        raise CancelRequested()
    if init_res.status_code >= 400:
        raise RuntimeError(f"Colab rejected transfer init (HTTP {init_res.status_code})")
    init_data = init_res.json()
    uid = init_data["upload_id"]
    chunk_limit = min(UPLOAD_CHUNK_BYTES, int(init_data.get("max_chunk_bytes") or UPLOAD_CHUNK_BYTES))

    t0 = time.monotonic()
    sent = 0
    with open(file_path, "rb") as fh:
        while sent < size_bytes:
            if cancel_ev.is_set():
                raise CancelRequested()
            buf = fh.read(chunk_limit)
            if not buf:
                break
            offset = sent
            for attempt in range(4):
                if cancel_ev.is_set():
                    raise CancelRequested()
                try:
                    r = requests.put(
                        f"{colab_url}/api/v1/transfers/{transfer_id}/upload/{uid}/chunk",
                        params={"offset": offset},
                        data=buf,
                        headers={**headers, "Content-Type": "application/octet-stream"},
                        timeout=(15, 90),
                    )
                    if r.status_code == 499:
                        raise CancelRequested()
                    if r.status_code < 400:
                        break
                    if attempt == 3:
                        raise RuntimeError(f"Chunk upload HTTP {r.status_code}")
                except CancelRequested:
                    raise
                except Exception as exc:
                    if attempt == 3:
                        raise RuntimeError(f"Transfer upload interrupted: {exc}") from exc
                time.sleep(0.75 * (2 ** attempt))
            sent += len(buf)
            dt = max(0.05, time.monotonic() - t0)
            spd = sent / dt
            pct = round(min(99.5, 100.0 * sent / size_bytes), 1) if size_bytes else 100.0
            eta = round((size_bytes - sent) / spd, 1) if spd > 1000 and size_bytes > sent else None
            broadcaster.update_file(
                idx,
                transfer_status="transferring",
                transferred_bytes=sent,
                transfer_pct=pct,
                transfer_speed_bps=round(spd, 1),
                transfer_eta_s=eta,
            )

    comp = requests.post(
        f"{colab_url}/api/v1/transfers/{transfer_id}/upload/{uid}/complete",
        json={"sha256": sha256_hex},
        headers=headers,
        timeout=45,
    )
    if comp.status_code == 499:
        raise CancelRequested()
    if comp.status_code >= 400:
        raise RuntimeError(f"Colab integrity verification failed (HTTP {comp.status_code})")
    return comp.json()


def _download_torrent(selection, work_dir, bc, check_cancel):
    import libtorrent as lt

    files = selection["files"]
    if not files:
        raise ValueError("No torrent files selected.")
    if selection.get("magnet"):
        params = lt.parse_magnet_uri(selection["magnet"])
    else:
        params = lt.add_torrent_params()
        params.ti = lt.torrent_info(base64.b64decode(selection["torrent_b64"], validate=True))
    root = work_dir.resolve()
    params.save_path = str(root)
    params.flags |= lt.torrent_flags.default_dont_download
    params.flags &= ~(lt.torrent_flags.paused | lt.torrent_flags.auto_managed)
    session = lt.session()
    handle = session.add_torrent(params)
    try:
        deadline = time.monotonic() + 180
        while not handle.status().has_metadata:
            check_cancel()
            if time.monotonic() > deadline:
                raise RuntimeError("GitHub runner could not retrieve magnet metadata within 3 minutes.")
            time.sleep(0.5)
        fs = handle.torrent_file().files()
        priorities = [0] * fs.num_files()
        rows = []
        for f in files:
            idx, rel, size = f["index"], f["path"], f["size_bytes"]
            if (not 0 <= idx < len(priorities) or priorities[idx] or size <= 0
                    or fs.file_path(idx).replace("\\", "/") != rel or fs.file_size(idx) != size
                    or fs.file_flags(idx) & (lt.file_storage.flag_pad_file | lt.file_storage.flag_symlink)):
                raise ValueError("Torrent metadata does not match the selected files.")
            relative = Path(rel)
            target = (root / relative).resolve()
            if relative.is_absolute() or ".." in relative.parts or root not in target.parents:
                raise ValueError("Torrent file path is not safe.")
            # Use independent storage names while preserving original paths for Colab subtitle matching.
            target = root / f"selected_{idx:06d}"
            handle.rename_file(idx, target.name)
            rows.append((idx, target, rel, size))
            priorities[idx] = 4
        with bc.lock:
            bc.state["files"] = [dict(index=i, filename=Path(rel).name, rel_path=rel, total_bytes=size,
                                      downloaded_bytes=0, download_pct=0.0, download_status="downloading",
                                      transfer_status="not_started", transfer_expected=True)
                                 for i, (_, _, rel, size) in enumerate(rows)]
        bc.emit(workflow_state="downloading", stage="downloading", operation="Downloading selected torrent files on GitHub Actions.")
        handle.prioritize_files(priorities)
        deadline = time.monotonic() + 300
        last_total = -1
        while True:
            check_cancel()
            status = handle.status()
            progress = handle.file_progress(lt.torrent_handle.piece_granularity)
            done = [min(size, int(progress[idx])) for idx, _, _, size in rows]
            for i, ((_, _, _, size), amount) in enumerate(zip(rows, done)):
                bc.update_file(i, downloaded_bytes=amount, download_pct=100.0 * amount / size)
            if all(n == row[3] for n, row in zip(done, rows)):
                break
            if status.errc.value():
                raise RuntimeError(f"GitHub torrent engine error: {status.errc.message()}")
            if sum(done) > last_total:
                last_total = sum(done)
                deadline = time.monotonic() + 300
            if time.monotonic() > deadline:
                raise RuntimeError("No selected torrent pieces downloaded on the GitHub runner for 5 minutes.")
            time.sleep(1)
        handle.pause()
        # Completion alerts can precede file materialization; wait for the storage flush.
        handle.flush_cache()
        deadline = time.monotonic() + 30
        while time.monotonic() < deadline:
            check_cancel()
            session.wait_for_alert(200)
            if any(isinstance(a, lt.cache_flushed_alert) for a in session.pop_alerts()):
                break
        else:
            raise RuntimeError("GitHub torrent storage did not flush in time.")
        for i, (_, path, rel, size) in enumerate(rows):
            check_cancel()
            if not path.is_file() or path.stat().st_size != size:
                raise RuntimeError(f"GitHub runner could not verify the selected file: {Path(rel).name}.")
            sha = hashlib.sha256()
            with path.open("rb") as src:
                for block in iter(lambda: src.read(DL_CHUNK_BYTES), b""):
                    check_cancel()
                    sha.update(block)
            digest = sha.hexdigest()
            bc.update_file(i, download_status="completed", verification_status="completed", sha256=digest)
            yield i, path, rel, digest, size
    finally:
        session.remove_torrent(handle)


def run_job(
    *,
    job_id: str,
    urls: list[str],
    out_dir: Path,
    colab_url: str | None = None,
    transfer_id: str | None = None,
    transfer_token: str | None = None,
    transfer_mode: str = "auto",
    connections: int = 4,
    repo_dir: Path | None = None,
    artifact_quota_bytes: int = DEFAULT_ARTIFACT_QUOTA_BYTES,
    enable_git_state: bool = True,
    torrent_selection: bool = False,
) -> dict:
    out_dir.mkdir(parents=True, exist_ok=True)
    work_dir = out_dir / "work"
    artifact_dir = out_dir / "artifacts"
    work_dir.mkdir(parents=True, exist_ok=True)
    state_path = out_dir / "state.json"

    gh_tok = os.environ.get("GITHUB_TOKEN") or None
    git_pub = GitStatePublisher(repo_dir or Path.cwd(), job_id, token=gh_tok) if enable_git_state else None
    bc = ProgressBroadcaster(
        job_id=job_id,
        out_state_path=state_path,
        colab_url=colab_url,
        transfer_id=transfer_id,
        transfer_token=transfer_token,
        git_pub=git_pub,
    )
    cancel_ev = threading.Event()
    transfer_q: queue.Queue[tuple | None] = queue.Queue()
    xfer_thread: threading.Thread | None = None
    direct_enabled = bool(colab_url and transfer_id and transfer_token) and transfer_mode != "artifact"

    def check_cancel():
        if cancel_ev.is_set() or (git_pub and git_pub.is_cancelled()):
            cancel_ev.set()
            raise CancelRequested()

    try:
        # 1. Initialization events
        bc.emit(workflow_state="runner_initializing", stage="initialization", operation="Initializing environment.")
        disk_free = shutil.disk_usage(out_dir).free
        bc.emit(
            workflow_state="runner_initializing",
            stage="initialization",
            operation=f"Checking available storage ({disk_free / (1024 ** 3):.1f} GB free).",
        )
        bc.emit(workflow_state="runner_initializing", stage="initialization", operation="Preparing download engine.")
        with bc.lock:
            bc.state["benchmarks"]["init_done_at"] = time.time()
            bc.state["benchmarks"]["init_duration_s"] = round(bc.state["benchmarks"]["init_done_at"] - bc.started_ts, 2)

        # 2. Source inspection
        bc.emit(workflow_state="runner_initializing", stage="source_inspection", operation="Connecting to download source.")
        bc.emit(workflow_state="runner_initializing", stage="source_inspection", operation="Retrieving metadata.")

        http = requests.Session()
        http.headers.update({"User-Agent": USER_AGENT})
        inspected = []
        for idx, url in enumerate(urls if not torrent_selection else []):
            check_cancel()
            if url.strip().lower().startswith("magnet:?"):
                msg = (
                    "Magnet links must be inspected first so you can select which videos to download. "
                    "Use the Magnet tab to retrieve the file list and select videos."
                )
                bc.emit(workflow_state="failed", stage="source_inspection", operation=msg, status="failed", error=msg)
                bc.flush_now()
                return bc.state
            if urlparse(url).path.lower().endswith(".torrent"):
                msg = (
                    ".torrent files must be inspected first so you can select videos before downloading. "
                    "Use the .torrent tab to inspect files."
                )
                bc.emit(workflow_state="failed", stage="source_inspection", operation=msg, status="failed", error=msg)
                bc.flush_now()
                return bc.state
            fallback_name = f"video_{idx + 1:02d}.bin"
            url_tail = urlparse(url).path.rstrip("/").split("/")[-1]
            if url_tail and "." in url_tail:
                fallback_name = _safe_filename(unquote(url_tail), fallback_name)
            total_size = None
            resolved_name = fallback_name
            try:
                head_r = http.head(url, allow_redirects=True, timeout=15)
                if head_r.status_code < 400:
                    cd = _parse_content_disposition(head_r.headers.get("Content-Disposition"))
                    if cd:
                        resolved_name = _safe_filename(cd, fallback_name)
                    cl = head_r.headers.get("Content-Length")
                    if cl and cl.isdigit() and int(cl) > 0:
                        total_size = int(cl)
                head_r.close()
            except requests.RequestException:
                pass
            inspected.append({
                "index": idx,
                "url": url,
                "filename": resolved_name,
                "rel_path": resolved_name,
                "total_bytes": total_size,
                "downloaded_bytes": 0,
                "download_pct": 0.0,
                "download_speed_bps": None,
                "download_eta_s": None,
                "download_status": "waiting",
                "verification_status": "waiting",
                "sha256": None,
                "transfer_status": "not_started",
                "transferred_bytes": 0,
                "transfer_pct": 0.0,
                "transfer_speed_bps": None,
                "transfer_eta_s": None,
                "transfer_expected": True,
                "artifact_staged": False,
                "error": None,
            })

        with bc.lock:
            bc.state["files"] = inspected
        bc.emit(
            workflow_state="runner_initializing",
            stage="source_inspection",
            operation=f"Inspecting available files ({len(inspected)} found).",
        )
        bc.emit(
            workflow_state="downloading",
            stage="source_inspection",
            operation=f"Preparing download queue ({len(inspected)} file(s)).",
        )

        # 3. Producer-consumer pipeline: download files & immediately transfer each verified file!
        transfer_errors: list[str] = []
        artifact_used_bytes = [0]
        dl_errors: list[str] = []
        dl_t0 = time.monotonic()

        def transfer_worker():
            xfer_t0 = None
            while True:
                item = transfer_q.get()
                if item is None:
                    break
                if cancel_ev.is_set():
                    continue
                idx, path, rel_path, sha256_hex, size_bytes = item
                if xfer_t0 is None:
                    xfer_t0 = time.monotonic()
                if torrent_selection and transfer_errors:
                    continue  # Never process videos after a matched subtitle transfer failed.
                fname = _safe_filename(Path(rel_path).name, path.name)
                if direct_enabled:
                    bc.update_file(idx, transfer_status="preparing", transfer_pct=0.0)
                    bc.emit(
                        workflow_state="transferring_to_colab",
                        stage="transfer_to_colab",
                        operation=f"Connecting to Colab to upload {fname}.",
                        filename=fname,
                    )
                    try:
                        res = _colab_chunked_upload(
                            colab_url=colab_url,
                            transfer_id=transfer_id,
                            transfer_token=transfer_token,
                            file_path=path,
                            rel_path=rel_path,
                            sha256_hex=sha256_hex,
                            idx=idx,
                            broadcaster=bc,
                            cancel_ev=cancel_ev,
                        )
                        bc.update_file(
                            idx,
                            transfer_status="completed",
                            transferred_bytes=size_bytes,
                            transfer_pct=100.0,
                            transfer_eta_s=0.0,
                            queued_for_processing=bool(res.get("queued_for_processing")),
                        )
                        bc.emit(
                            workflow_state="transferring_to_colab",
                            stage="transfer_to_colab",
                            operation=f"Transfer completed and verified on Colab: {fname}.",
                            filename=fname,
                            progress_pct=100.0,
                            status="completed",
                        )
                        path.unlink(missing_ok=True)
                        continue
                    except CancelRequested:
                        bc.update_file(idx, transfer_status="cancelled")
                        return
                    except Exception as exc:
                        msg = str(exc)
                        if transfer_mode == "direct_colab":
                            transfer_errors.append(f"{fname}: {msg}")
                            bc.update_file(idx, transfer_status="failed", error=msg)
                            bc.emit(
                                workflow_state="transferring_to_colab",
                                stage="transfer_to_colab",
                                operation=f"Direct transfer failed for {fname}.",
                                filename=fname,
                                status="failed",
                                error=msg,
                            )
                            continue
                        bc.emit(
                            workflow_state="transferring_to_colab",
                            stage="transfer_to_colab",
                            operation=f"Direct Colab transfer unavailable for {fname}; checking ephemeral artifact fallback.",
                            filename=fname,
                            status="retrying",
                        )

                # Artifact fallback (within Free private-repo 500 MB quota budget)
                if artifact_used_bytes[0] + size_bytes > artifact_quota_bytes:
                    err = (
                        f"{fname} ({size_bytes / 1048576:.1f} MB) exceeds GitHub's 500 MB private-repo artifact "
                        f"storage budget while Colab is offline. Connect Colab for direct streaming transfer."
                    )
                    transfer_errors.append(err)
                    bc.update_file(idx, transfer_status="failed", error=err)
                    bc.emit(
                        stage="transfer_to_colab",
                        operation=f"Artifact quota exceeded for {fname}.",
                        filename=fname,
                        status="failed",
                        error=err,
                    )
                    continue
                artifact_dir.mkdir(parents=True, exist_ok=True)
                dest = artifact_dir / fname
                if dest.exists():
                    stem = Path(fname).stem
                    suf = Path(fname).suffix
                    n = 2
                    while (artifact_dir / f"{stem}_{n}{suf}").exists():
                        n += 1
                    fname = f"{stem}_{n}{suf}"
                    dest = artifact_dir / fname
                    rel_path = fname
                    bc.update_file(idx, filename=fname, rel_path=rel_path)
                shutil.move(str(path), str(dest))
                artifact_used_bytes[0] += size_bytes
                bc.update_file(
                    idx,
                    transfer_status="artifact_ready",
                    transferred_bytes=size_bytes,
                    transfer_pct=100.0,
                    artifact_staged=True,
                )
                with bc.lock:
                    bc.state["artifacts"].append({"filename": fname, "rel_path": rel_path, "size_bytes": size_bytes, "sha256": sha256_hex})
                bc.emit(
                    workflow_state="download_completed",
                    stage="transfer_to_colab",
                    operation=f"Prepared {fname} as ephemeral artifact (1-day retention).",
                    filename=fname,
                    progress_pct=100.0,
                    status="completed",
                )
            if xfer_t0 is not None:
                with bc.lock:
                    bc.state["benchmarks"]["transfer_done_at"] = time.time()
                    bc.state["benchmarks"]["transfer_duration_s"] = round(time.monotonic() - xfer_t0, 2)

        xfer_thread = threading.Thread(target=transfer_worker, daemon=True, name="msd-xfer-worker")
        xfer_thread.start()

        if torrent_selection:
            try:
                if not direct_enabled or transfer_mode != "direct_colab":
                    raise RuntimeError("Selected torrents require a direct Colab handoff.")
                with requests.get(f"{colab_url}/api/v1/transfers/{transfer_id}/torrent-selection",
                                  headers={"Authorization": f"Bearer {transfer_token}"},
                                  timeout=30, allow_redirects=False) as response:
                    if response.status_code != 200:
                        raise RuntimeError(f"Could not retrieve selected torrent files (HTTP {response.status_code}).")
                    selection = response.json()
                for item in _download_torrent(selection, work_dir, bc, check_cancel):
                    transfer_q.put(item)
            except CancelRequested:
                raise
            except Exception as exc:
                dl_errors.append(str(exc))
                bc.emit(workflow_state="downloading", stage="downloading",
                        operation="GitHub runner could not download the selected torrent files.",
                        status="failed", error=str(exc))

        for idx, spec in enumerate(inspected):
            check_cancel()
            url = spec["url"]
            fname = spec["filename"]
            dest = work_dir / f"{idx:02d}_{fname}"
            bc.update_file(idx, download_status="downloading")
            bc.emit(
                workflow_state="downloading",
                stage="downloading",
                operation=f"Starting download: {fname}.",
                filename=fname,
                progress_pct=0.0,
            )
            file_t0 = time.monotonic()
            last_emit_pct = -10.0
            try:
                max_attempts = 3
                resp = None
                for attempt in range(1, max_attempts + 1):
                    check_cancel()
                    try:
                        cand = _open_download_stream(requests.Session(), url)
                        if cand.status_code in (429, 502, 503, 504) and attempt < max_attempts:
                            code = cand.status_code
                            cand.close()
                            bc.emit(
                                workflow_state="downloading",
                                stage="downloading",
                                operation=f"Transient HTTP {code} for {fname}; retrying ({attempt}/{max_attempts - 1}).",
                                filename=fname,
                                status="retrying",
                            )
                            time.sleep(0.5 * attempt)
                            continue
                        resp = cand
                        break
                    except requests.RequestException as req_exc:
                        if attempt >= max_attempts:
                            raise
                        bc.emit(
                            workflow_state="downloading",
                            stage="downloading",
                            operation=f"Temporary error downloading {fname}; retrying ({attempt}/{max_attempts - 1}).",
                            filename=fname,
                            status="retrying",
                            error=str(req_exc),
                        )
                        time.sleep(0.5 * attempt)
                assert resp is not None
                try:
                    if resp.status_code >= 400:
                        raise RuntimeError(f"HTTP {resp.status_code} while downloading {fname}")
                    cd = _parse_content_disposition(resp.headers.get("Content-Disposition"))
                    if cd:
                        fname = _safe_filename(cd, fname)
                        new_dest = work_dir / f"{idx:02d}_{fname}"
                        dest = new_dest
                        bc.update_file(idx, filename=fname, rel_path=fname)
                    cl = resp.headers.get("Content-Length")
                    total = int(cl) if cl and cl.isdigit() and int(cl) > 0 else spec["total_bytes"]
                    if total:
                        bc.update_file(idx, total_bytes=total)

                    h = hashlib.sha256()
                    done = 0
                    win_bytes = 0
                    win_t0 = time.monotonic()
                    spd = None
                    with open(dest, "wb") as out:
                        first = True
                        for chunk in resp.iter_content(chunk_size=DL_CHUNK_BYTES):
                            check_cancel()
                            if not chunk:
                                continue
                            if first:
                                first = False
                                with bc.lock:
                                    if bc.state["benchmarks"]["first_byte_at"] is None:
                                        bc.state["benchmarks"]["first_byte_at"] = time.time()
                                ct = (resp.headers.get("Content-Type") or "").lower()
                                low = chunk[:256].lstrip().lower()
                                if "text/html" in ct and (low.startswith(b"<!doctype html") or low.startswith(b"<html")):
                                    raise RuntimeError("Source returned an HTML web page instead of a media file.")
                            out.write(chunk)
                            h.update(chunk)
                            n = len(chunk)
                            done += n
                            win_bytes += n
                            now_m = time.monotonic()
                            if now_m - win_t0 >= 0.4:
                                spd = win_bytes / (now_m - win_t0)
                                win_bytes = 0
                                win_t0 = now_m
                            pct = round(min(99.9, 100.0 * done / total), 1) if total else None
                            eta = round((total - done) / spd, 1) if (total and spd and spd > 1000 and total > done) else None
                            bc.update_file(
                                idx,
                                downloaded_bytes=done,
                                download_pct=pct if pct is not None else 0.0,
                                download_speed_bps=round(spd, 1) if spd else None,
                                download_eta_s=eta,
                            )
                            if pct is not None and pct - last_emit_pct >= 25.0:
                                last_emit_pct = pct
                                bc.emit(
                                    workflow_state="downloading",
                                    stage="downloading",
                                    operation=f"{fname}: {pct:.0f}% downloaded.",
                                    filename=fname,
                                    progress_pct=pct,
                                    downloaded_bytes=done,
                                    total_bytes=total,
                                    download_speed_bps=spd,
                                    eta_s=eta,
                                )
                    sha256_hex = h.hexdigest().lower()
                    if done <= 0:
                        raise RuntimeError(f"Downloaded file {fname} is empty.")
                    if total and done != total:
                        raise RuntimeError(f"Integrity check failed for {fname}: expected {total} bytes, got {done} bytes.")
                    avg_spd = done / max(0.05, time.monotonic() - file_t0)
                    bc.update_file(
                        idx,
                        total_bytes=done,
                        downloaded_bytes=done,
                        download_pct=100.0,
                        download_speed_bps=round(avg_spd, 1),
                        download_eta_s=0.0,
                        download_status="completed",
                        verification_status="verifying",
                        sha256=sha256_hex,
                    )
                    bc.emit(
                        workflow_state="downloading",
                        stage="downloading",
                        operation=f"{fname}: Download completed. Verifying file integrity.",
                        filename=fname,
                        progress_pct=100.0,
                        downloaded_bytes=done,
                        total_bytes=done,
                    )
                    bc.update_file(idx, verification_status="completed")
                    bc.emit(
                        workflow_state="downloading",
                        stage="verification",
                        operation=f"File verification successful: {fname} (SHA-256 {sha256_hex[:12]}).",
                        filename=fname,
                        progress_pct=100.0,
                        status="completed",
                    )
                    transfer_q.put((idx, dest, fname, sha256_hex, done))
                finally:
                    resp.close()
            except CancelRequested:
                raise
            except Exception as exc:
                err = str(exc)
                dl_errors.append(f"{fname}: {err}")
                bc.update_file(idx, download_status="failed", verification_status="failed", transfer_status="failed", error=err)
                bc.emit(
                    workflow_state="downloading",
                    stage="downloading",
                    operation=f"Download failed for {fname}.",
                    filename=fname,
                    status="failed",
                    error=err,
                )

        with bc.lock:
            bc.state["benchmarks"]["download_done_at"] = time.time()
            bc.state["benchmarks"]["download_duration_s"] = round(time.monotonic() - dl_t0, 2)
        if not dl_errors:
            bc.emit(
                workflow_state="download_completed",
                stage="downloading",
                operation="All downloads completed.",
                progress_pct=100.0,
                status="completed",
            )

        transfer_q.put(None)
        xfer_thread.join()

        all_errors = dl_errors + transfer_errors
        final_ok = len(all_errors) == 0
        staged_artifacts = any(f.get("artifact_staged") for f in bc.state["files"])
        if direct_enabled and colab_url and transfer_id and transfer_token:
            try:
                requests.post(
                    f"{colab_url}/api/v1/transfers/{transfer_id}/finish",
                    json={"success": final_ok and not staged_artifacts, "error": all_errors[0] if all_errors else None, "cancelled": False},
                    headers={"Authorization": f"Bearer {transfer_token}"},
                    timeout=20,
                )
            except requests.RequestException:
                pass

        with bc.lock:
            bc.state["benchmarks"]["total_duration_s"] = round(time.time() - bc.started_ts, 2)
        if not final_ok:
            bc.emit(
                workflow_state="failed",
                stage="completion",
                operation="Remote download workflow finished with errors.",
                status="failed",
                error=all_errors[0],
            )
        elif staged_artifacts:
            bc.emit(
                workflow_state="download_completed",
                stage="completion",
                operation="Downloads verified & staged as temporary artifact; ready for Colab handoff.",
                progress_pct=100.0,
                status="completed",
            )
        else:
            bc.emit(
                workflow_state="transfer_completed",
                stage="completion",
                operation="All files transferred. Processing handoff completed.",
                progress_pct=100.0,
                status="completed",
            )
        bc.flush_now()
        return bc.state
    except CancelRequested:
        bc.emit(
            workflow_state="cancelled",
            stage="cancellation",
            operation="Workflow cancelled.",
            status="cancelled",
        )
        if colab_url and transfer_id and transfer_token:
            try:
                requests.post(
                    f"{colab_url}/api/v1/transfers/{transfer_id}/cancel",
                    headers={"Authorization": f"Bearer {transfer_token}"},
                    timeout=10,
                )
            except requests.RequestException:
                pass
        bc.flush_now()
        return bc.state
    finally:
        cancel_ev.set()
        try:
            transfer_q.put_nowait(None)
        except Exception:
            pass
        if xfer_thread is not None and xfer_thread.is_alive():
            xfer_thread.join(timeout=5)
        if git_pub:
            git_pub.close()


def main() -> int:
    job_id = os.environ.get("MSD_JOB_ID") or uuid4().hex[:12]
    raw_urls = os.environ.get("MSD_URLS_JSON") or "[]"
    try:
        urls = [str(u).strip() for u in json.loads(raw_urls) if str(u).strip()]
    except Exception:
        urls = [u.strip() for u in raw_urls.splitlines() if u.strip()]
    torrent_selection = os.environ.get("MSD_TORRENT_SELECTION") == "true"
    if not urls and not torrent_selection:
        raise SystemExit("MSD_URLS_JSON is empty")
    res = run_job(
        job_id=job_id,
        urls=urls,
        out_dir=Path("_msd_out"),
        colab_url=os.environ.get("MSD_COLAB_URL") or None,
        transfer_id=os.environ.get("MSD_TRANSFER_ID") or None,
        transfer_token=os.environ.get("MSD_TRANSFER_TOKEN") or None,
        transfer_mode=os.environ.get("MSD_TRANSFER_MODE") or "auto",
        connections=max(1, min(8, int(os.environ.get("MSD_CONNECTIONS") or "4"))),
        repo_dir=Path.cwd(),
        torrent_selection=torrent_selection,
    )
    return 0 if res.get("workflow_state") in ("transfer_completed", "download_completed") else 1


if __name__ == "__main__":
    raise SystemExit(main())
