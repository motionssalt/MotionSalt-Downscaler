"""Remote download handoff sessions (GitHub Actions -> Colab direct streaming & ephemeral artifact pull)."""
from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import copy
import hashlib
import ipaddress
import json
import os
from pathlib import Path, PurePosixPath
import shutil
import socket
import threading
import time
from urllib.parse import urljoin, urlparse
from uuid import uuid4
import zipfile

import requests

from .auth import new_token, token_ok
from .errors import ApiError, not_found

SESSION_TTL_S = 8 * 3600
MAX_CHUNK_BYTES = 32 * 1024 * 1024
MIN_FREE_DISK_BYTES = 512 * 1024 * 1024
BUF = 1 << 20


def _sanitize_rel_path(rel_path: str | None, filename: str | None) -> str:
    raw = (rel_path or filename or "video.bin").replace("\\", "/").strip()
    parts = [p for p in PurePosixPath(raw).parts if p not in ("", ".", "..", "/")]
    if not parts:
        parts = ["video.bin"]
    clean = "/".join(parts)
    if clean.startswith("."):
        clean = "file_" + clean.lstrip(".")
    return clean


def _check_safe_url(url: str, *, allow_private: bool = False) -> None:
    parsed = urlparse(url)
    scheme = (parsed.scheme or "").lower()
    if scheme not in ("https", "http"):
        raise ApiError(422, "invalid_url", "Transfer URL must use HTTPS or HTTP.")
    if not allow_private and scheme != "https":
        raise ApiError(422, "insecure_url", "Transfer URL must use HTTPS.")
    host = (parsed.hostname or "").strip().lower()
    if not host:
        raise ApiError(422, "invalid_url", "Transfer URL host is missing.")
    if allow_private:
        return
    if host in ("localhost", "ip6-localhost", "metadata.google.internal"):
        raise ApiError(422, "ssrf_blocked", f"Blocked local/internal host: {host}")
    try:
        infos = socket.getaddrinfo(host, None)
    except socket.gaierror as exc:
        raise ApiError(422, "dns_failed", f"Could not resolve host {host}: {exc}") from exc
    for info in infos:
        addr = info[4][0].split("%", 1)[0]
        ip = ipaddress.ip_address(addr)
        if (
            ip.is_private
            or ip.is_loopback
            or ip.is_link_local
            or ip.is_multicast
            or ip.is_reserved
            or ip.is_unspecified
        ):
            raise ApiError(422, "ssrf_blocked", f"Blocked private or link-local address for {host}")


class TransferManager:
    def __init__(self, ctx):
        self.ctx = ctx
        self.root = Path(ctx.content_dir) / "msd-transfers"
        self.root.mkdir(parents=True, exist_ok=True)
        self.lock = threading.RLock()
        self.closed = threading.Event()
        self.pool = ThreadPoolExecutor(max_workers=2, thread_name_prefix="msd-xfer")
        self.sessions: dict[str, dict] = {}
        self._uploads: dict[str, dict] = {}
        self.state_path = Path(ctx.content_dir) / "msd-transfers-state.json"
        self._load_previous()

    def close(self):
        self.closed.set()
        with self.lock:
            for s in self.sessions.values():
                ev = s.get("_cancel")
                if ev:
                    ev.set()
        self.pool.shutdown(wait=False, cancel_futures=True)

    def _persist(self):
        try:
            with self.lock:
                snap = [self._public(s) for s in list(self.sessions.values())[-25:]]
            tmp = self.state_path.with_suffix(".tmp")
            tmp.write_text(json.dumps(snap, default=str))
            os.replace(tmp, self.state_path)
        except Exception:  # noqa: BLE001
            pass

    def _load_previous(self):
        try:
            data = json.loads(self.state_path.read_text())
        except (OSError, ValueError):
            return
        for row in data if isinstance(data, list) else []:
            if not isinstance(row, dict) or "id" not in row:
                continue
            tid = row["id"]
            if row.get("state") in ("active", "waiting", "transferring", "initializing"):
                row["state"] = "interrupted"
            row.setdefault("timeline", [])
            row["_token"] = None
            row["_cancel"] = threading.Event()
            row["_staging"] = str(self.root / tid / "staging")
            self.sessions[tid] = row

    def _public(self, s: dict) -> dict:
        return copy.deepcopy({k: v for k, v in s.items() if not k.startswith("_")})

    def authorize_runner(self, tid: str, supplied_token: str | None) -> dict:
        if token_ok(supplied_token, self.ctx.token):
            with self.lock:
                s = self.sessions.get(tid)
                if not s:
                    raise not_found("Transfer session")
                return s
        with self.lock:
            s = self.sessions.get(tid)
            if not s:
                raise not_found("Transfer session")
            expected = s.get("_token")
            if not expected or not token_ok(supplied_token, expected):
                raise ApiError(401, "unauthorized", "Invalid or expired transfer token.")
            if time.time() > float(s.get("expires_at") or 0):
                raise ApiError(401, "token_expired", "Transfer token expired.")
            return s

    def create_session(
        self,
        *,
        remote_job_id: str | None = None,
        expected_files: int = 0,
        auto_process: dict | None = None,
        source_type: str = "github_actions",
        torrent: dict | None = None,
    ) -> dict:
        tid = uuid4().hex[:12]
        xfer_token = new_token()
        self.ctx.bus.add_secret(xfer_token)
        batch_dir = Path(self.ctx.content_dir) / "msd-downloads" / f"gh-{tid}"
        staging_dir = self.root / tid / "staging"
        staging_dir.mkdir(parents=True, exist_ok=True)
        bid, colab_job_id = self.ctx.sources.begin_remote_batch(
            tid,
            batch_dir,
            expected=expected_files,
            auto_process=auto_process,
            source_type=source_type,
        )
        now = time.time()
        session = {
            "id": tid,
            "remote_job_id": remote_job_id or tid,
            "source_type": source_type,
            "batch_id": bid,
            "job_id": colab_job_id,
            "state": "waiting",
            "workflow_state": "waiting_for_runner",
            "stage": "waiting_for_runner",
            "current_operation": "Waiting for remote transfer",
            "overall_pct": 0.0,
            "download_speed_bps": None,
            "transfer_speed_bps": None,
            "downloaded_bytes": 0,
            "total_bytes": 0,
            "transferred_bytes": 0,
            "eta_s": None,
            "expected_files": max(0, int(expected_files)),
            "files": [],
            "timeline": [],
            "transferred_files": [],
            "error": None,
            "benchmarks": {"session_created_at": now},
            "created_at": now,
            "updated_at": now,
            "expires_at": now + SESSION_TTL_S,
            "_token": xfer_token,
            "_torrent": torrent,
            "_cancel": threading.Event(),
            "_staging": str(staging_dir),
            "_batch_dir": str(batch_dir),
        }
        with self.lock:
            self.sessions[tid] = session
        self._persist()
        out = self._public(session)
        out["transfer_token"] = xfer_token
        return out

    def runner_torrent(self, tid: str) -> dict:
        with self.lock:
            s = self.sessions.get(tid)
            if not s or not s.get("_torrent") or s["state"] not in ("waiting", "active"):
                raise not_found("Torrent selection")
            return s["_torrent"]

    def list(self) -> list[dict]:
        with self.lock:
            return [self._public(s) for s in reversed(list(self.sessions.values()))]

    def get(self, tid: str) -> dict:
        with self.lock:
            s = self.sessions.get(tid)
            if not s:
                raise not_found("Transfer session")
            return self._public(s)

    def ingest_event(self, tid: str, payload: dict) -> dict:
        with self.lock:
            s = self.sessions.get(tid)
            if not s:
                raise not_found("Transfer session")
            if s.get("state") == "cancelled":
                return self._public(s)
            now = time.time()
            s["updated_at"] = now
            for k in (
                "workflow_state",
                "stage",
                "current_operation",
                "overall_pct",
                "download_speed_bps",
                "transfer_speed_bps",
                "downloaded_bytes",
                "total_bytes",
                "transferred_bytes",
                "eta_s",
                "error",
            ):
                if k in payload and payload[k] is not None:
                    s[k] = payload[k]
            wf = s.get("workflow_state")
            if wf in ("completed", "transfer_completed"):
                s["state"] = "completed"
            elif wf == "failed":
                s["state"] = "failed"
            elif wf == "cancelled":
                s["state"] = "cancelled"
            elif wf:
                s["state"] = "active"
            if isinstance(payload.get("files"), list):
                s["files"] = copy.deepcopy(payload["files"])
            if isinstance(payload.get("benchmarks"), dict):
                s["benchmarks"].update(payload["benchmarks"])
            ev = payload.get("event")
            if isinstance(ev, dict):
                tl = s.setdefault("timeline", [])
                eid = ev.get("event_id")
                if not eid or all(x.get("event_id") != eid for x in tl):
                    tl.append(copy.deepcopy(ev))
                    if len(tl) > 120:
                        del tl[: len(tl) - 120]
                op = ev.get("operation") or ev.get("message")
                if op and ev.get("milestone", True):
                    self.ctx.alog.info(f"[GitHub] {op}", scope="http")
        self.ctx.bus.emit(
            "info",
            "download",
            "github_transfer",
            s.get("current_operation") or "Remote update",
            data={"transfer_id": tid, "workflow_state": s.get("workflow_state"), "overall_pct": s.get("overall_pct")},
            kind="state",
        )
        self._persist()
        return self._public(s)

    def init_upload(self, tid: str, filename: str, rel_path: str | None, size_bytes: int, sha256_hex: str | None) -> dict:
        with self.lock:
            s = self.sessions.get(tid)
            if not s:
                raise not_found("Transfer session")
            if s.get("_cancel") and s["_cancel"].is_set():
                raise ApiError(499, "cancelled", "Transfer session was cancelled.")
            staging_dir = Path(s["_staging"])
        free = shutil.disk_usage(self.ctx.content_dir).free
        if free < MIN_FREE_DISK_BYTES + max(0, int(size_bytes)):
            raise ApiError(507, "low_disk", f"Not enough disk space on Colab ({free / 1048576:.0f} MB free).")
        safe_rel = _sanitize_rel_path(rel_path, filename)
        uid = uuid4().hex[:12]
        staging_dir.mkdir(parents=True, exist_ok=True)
        part_path = staging_dir / f"{uid}.part"
        part_path.write_bytes(b"")
        rec = {
            "id": uid,
            "transfer_id": tid,
            "filename": Path(safe_rel).name,
            "rel_path": safe_rel,
            "size_bytes": int(size_bytes),
            "sha256": sha256_hex.lower() if sha256_hex else None,
            "received_bytes": 0,
            "part_path": str(part_path),
            "started_at": time.monotonic(),
            "last_chunk_at": time.monotonic(),
        }
        with self.lock:
            self._uploads[uid] = rec
            s["state"] = "active"
            s["workflow_state"] = "transferring_to_colab"
            s["updated_at"] = time.time()
        return {"upload_id": uid, "rel_path": safe_rel, "max_chunk_bytes": MAX_CHUNK_BYTES}

    def write_chunk(self, tid: str, uid: str, offset: int, data: bytes) -> dict:
        if len(data) > MAX_CHUNK_BYTES:
            raise ApiError(413, "chunk_too_large", f"Chunk exceeds {MAX_CHUNK_BYTES} byte limit.")
        with self.lock:
            s = self.sessions.get(tid)
            up = self._uploads.get(uid)
            if not s or not up or up["transfer_id"] != tid:
                raise not_found("Upload")
            if s.get("_cancel") and s["_cancel"].is_set():
                raise ApiError(499, "cancelled", "Transfer cancelled.")
            part = Path(up["part_path"])
        if offset < 0:
            raise ApiError(400, "invalid_offset", "Chunk offset must be non-negative.")
        with open(part, "r+b") as f:
            f.seek(offset)
            f.write(data)
        with self.lock:
            end_pos = max(int(up["received_bytes"]), offset + len(data))
            up["received_bytes"] = end_pos
            dt = max(0.05, time.monotonic() - up["started_at"])
            spd = end_pos / dt
            s["transferred_bytes"] = int(s.get("transferred_bytes") or 0) + len(data)
            s["transfer_speed_bps"] = round(spd, 1)
            s["updated_at"] = time.time()
            # Also reflect live transfer progress into file row if present
            for frow in s.get("files") or []:
                if frow.get("filename") == up["filename"] or frow.get("rel_path") == up["rel_path"]:
                    tot = int(up["size_bytes"] or frow.get("total_bytes") or 0)
                    pct = round(min(100.0, 100.0 * end_pos / tot), 1) if tot > 0 else 0.0
                    frow["transfer_status"] = "transferring"
                    frow["transferred_bytes"] = end_pos
                    frow["transfer_pct"] = pct
                    frow["transfer_speed_bps"] = round(spd, 1)
                    break
        return {"upload_id": uid, "received_bytes": end_pos}

    def complete_upload(self, tid: str, uid: str, sha256_hex: str | None = None) -> dict:
        with self.lock:
            s = self.sessions.get(tid)
            up = self._uploads.get(uid)
            if not s or not up or up["transfer_id"] != tid:
                raise not_found("Upload")
            if s.get("_cancel") and s["_cancel"].is_set():
                raise ApiError(499, "cancelled", "Transfer cancelled.")
            part = Path(up["part_path"])
            batch_dir = Path(s["_batch_dir"]).resolve()
            bid = s["batch_id"]
            expected_size = int(up["size_bytes"])
            expected_sha = (sha256_hex or up.get("sha256") or "").strip().lower()
            safe_rel = up["rel_path"]
        if not part.exists():
            raise not_found("Uploaded file")
        actual_size = part.stat().st_size
        if expected_size > 0 and actual_size != expected_size:
            part.unlink(missing_ok=True)
            raise ApiError(422, "size_mismatch", f"Transferred size mismatch: got {actual_size}, expected {expected_size}.")
        h = hashlib.sha256()
        with open(part, "rb") as f:
            for blk in iter(lambda: f.read(BUF), b""):
                h.update(blk)
        actual_sha = h.hexdigest().lower()
        if expected_sha and actual_sha != expected_sha:
            part.unlink(missing_ok=True)
            raise ApiError(422, "sha256_mismatch", f"SHA-256 mismatch on transferred file ({actual_sha[:12]} != {expected_sha[:12]}).")
        dest = (batch_dir / safe_rel).resolve()
        if dest != batch_dir and batch_dir not in dest.parents:
            part.unlink(missing_ok=True)
            raise ApiError(400, "invalid_path", "Destination escapes batch folder.")
        dest.parent.mkdir(parents=True, exist_ok=True)
        os.replace(part, dest)
        item = self.ctx.sources.ingest_remote_file(bid, dest, rel_path=safe_rel, source_type=s["source_type"])
        with self.lock:
            self._uploads.pop(uid, None)
            s["transferred_files"].append({
                "filename": dest.name,
                "rel_path": safe_rel,
                "size_bytes": actual_size,
                "sha256": actual_sha,
                "verified": True,
                "queued_for_processing": bool(item is not None and s.get("job_id")),
            })
            if s["benchmarks"].get("first_file_ready_at") is None:
                s["benchmarks"]["first_file_ready_at"] = time.time()
            for frow in s.get("files") or []:
                if frow.get("filename") == dest.name or frow.get("rel_path") == safe_rel:
                    frow["transfer_status"] = "completed"
                    frow["transfer_pct"] = 100.0
                    frow["transferred_bytes"] = actual_size
                    break
            s["updated_at"] = time.time()
        self._persist()
        return {
            "verified": True,
            "filename": dest.name,
            "rel_path": safe_rel,
            "size_bytes": actual_size,
            "sha256": actual_sha,
            "batch_id": bid,
            "job_id": s.get("job_id"),
            "queued_for_processing": bool(item is not None and s.get("job_id")),
            "item": item,
        }

    def start_artifact_pull(self, tid: str, url: str, expected_files: list[dict] | None = None) -> dict:
        allow_private = bool(getattr(self.ctx, "allow_private_urls", False))
        _check_safe_url(url, allow_private=allow_private)
        with self.lock:
            s = self.sessions.get(tid)
            if not s:
                raise not_found("Transfer session")
            s["state"] = "active"
            s["workflow_state"] = "transferring_to_colab"
            s["current_operation"] = "Pulling artifact into Colab"
            s["updated_at"] = time.time()
            cancel_ev = s["_cancel"]
        self.pool.submit(self._run_artifact_pull, tid, url, expected_files or [], allow_private, cancel_ev)
        return self.get(tid)

    def _run_artifact_pull(self, tid: str, url: str, expected_files: list[dict], allow_private: bool, cancel_ev: threading.Event):
        with self.lock:
            s = self.sessions.get(tid)
            if not s:
                return
            staging_dir = Path(s["_staging"])
            batch_dir = Path(s["_batch_dir"]).resolve()
            bid = s["batch_id"]
            source_type = s["source_type"]
        staging_dir.mkdir(parents=True, exist_ok=True)
        zip_path = staging_dir / f"artifact-{uuid4().hex[:8]}.zip"
        expected_map = {str(f.get("filename") or ""): f for f in expected_files if f.get("filename")}
        t0 = time.monotonic()
        try:
            cur_url = url
            resp = None
            for _ in range(5):
                _check_safe_url(cur_url, allow_private=allow_private)
                r = requests.get(cur_url, stream=True, allow_redirects=False, timeout=(20, 60))
                if r.status_code in (301, 302, 303, 307, 308) and r.headers.get("Location"):
                    next_url = urljoin(cur_url, r.headers["Location"])
                    r.close()
                    cur_url = next_url
                    continue
                resp = r
                break
            if resp is None or resp.status_code >= 400:
                code = resp.status_code if resp is not None else 502
                if resp is not None:
                    resp.close()
                raise ApiError(422, "artifact_download_failed", f"Artifact download failed with HTTP {code}")
            total = int(resp.headers.get("Content-Length") or 0)
            done = 0
            try:
                with open(zip_path, "wb") as out:
                    for chunk in resp.iter_content(chunk_size=BUF):
                        if cancel_ev.is_set() or self.closed.is_set():
                            raise ApiError(499, "cancelled", "Transfer cancelled.")
                        if not chunk:
                            continue
                        out.write(chunk)
                        done += len(chunk)
                        dt = max(0.05, time.monotonic() - t0)
                        spd = done / dt
                        with self.lock:
                            s = self.sessions.get(tid)
                            if s:
                                s["transferred_bytes"] = done
                                s["transfer_speed_bps"] = round(spd, 1)
                                if total > 0:
                                    s["overall_pct"] = round(min(99.0, 100.0 * done / total), 1)
                                s["updated_at"] = time.time()
            finally:
                resp.close()

            extracted_errors: list[dict] = []
            with zipfile.ZipFile(zip_path, "r") as zf:
                for info in zf.infolist():
                    if info.is_dir():
                        continue
                    safe_rel = _sanitize_rel_path(info.filename, info.filename)
                    target = (batch_dir / safe_rel).resolve()
                    if target != batch_dir and batch_dir not in target.parents:
                        raise ApiError(400, "zip_slip", f"Unsafe path inside archive: {info.filename}")
                    target.parent.mkdir(parents=True, exist_ok=True)
                    h = hashlib.sha256()
                    with zf.open(info, "r") as src_fh, open(target, "wb") as dst_fh:
                        for blk in iter(lambda: src_fh.read(BUF), b""):
                            if cancel_ev.is_set() or self.closed.is_set():
                                raise ApiError(499, "cancelled", "Transfer cancelled.")
                            dst_fh.write(blk)
                            h.update(blk)
                    actual_sha = h.hexdigest().lower()
                    spec = expected_map.get(target.name)
                    if spec and spec.get("sha256") and actual_sha != str(spec["sha256"]).lower():
                        target.unlink(missing_ok=True)
                        extracted_errors.append({"file": target.name, "message": "SHA-256 verification failed after extraction", "code": "sha256_mismatch"})
                        continue
                    try:
                        item = self.ctx.sources.ingest_remote_file(bid, target, rel_path=safe_rel, source_type=source_type)
                    except ApiError as exc:
                        extracted_errors.append({"file": target.name, "message": exc.message, "code": exc.code})
                        continue
                    with self.lock:
                        s = self.sessions.get(tid)
                        if s:
                            s["transferred_files"].append({
                                "filename": target.name,
                                "rel_path": safe_rel,
                                "size_bytes": target.stat().st_size,
                                "sha256": actual_sha,
                                "verified": True,
                                "queued_for_processing": bool(item is not None and s.get("job_id")),
                            })
                            for frow in s.get("files") or []:
                                if frow.get("filename") == target.name:
                                    frow["transfer_status"] = "completed"
                                    frow["transfer_pct"] = 100.0
                                    break
            self.ctx.sources.finish_remote_batch(bid, errors=extracted_errors)
            with self.lock:
                s = self.sessions.get(tid)
                if s:
                    if extracted_errors and not s["transferred_files"]:
                        s["state"] = "failed"
                        s["workflow_state"] = "failed"
                        s["error"] = extracted_errors[0]["message"]
                    else:
                        s["state"] = "completed"
                        s["workflow_state"] = "transfer_completed"
                        s["current_operation"] = "Artifact transferred & queued on Colab"
                        s["overall_pct"] = 100.0
                    s["updated_at"] = time.time()
            self._persist()
        except ApiError as exc:
            self.ctx.sources.finish_remote_batch(bid, errors=[{"message": exc.message, "code": exc.code}], cancelled=(exc.code == "cancelled"))
            with self.lock:
                s = self.sessions.get(tid)
                if s:
                    s["state"] = "cancelled" if exc.code == "cancelled" else "failed"
                    s["workflow_state"] = "cancelled" if exc.code == "cancelled" else "failed"
                    s["error"] = exc.message
                    s["updated_at"] = time.time()
            self._persist()
        except Exception as exc:  # noqa: BLE001
            self.ctx.sources.finish_remote_batch(bid, errors=[{"message": str(exc), "code": "artifact_error"}])
            with self.lock:
                s = self.sessions.get(tid)
                if s:
                    s["state"] = "failed"
                    s["workflow_state"] = "failed"
                    s["error"] = str(exc)
                    s["updated_at"] = time.time()
            self._persist()
        finally:
            zip_path.unlink(missing_ok=True)

    def finish(self, tid: str, *, success: bool = True, error: str | None = None, cancelled: bool = False) -> dict:
        with self.lock:
            s = self.sessions.get(tid)
            if not s:
                raise not_found("Transfer session")
            bid = s["batch_id"]
            staging_dir = Path(s["_staging"])
        errs = [{"message": error, "code": "remote_failed"}] if error and not success else None
        self.ctx.sources.finish_remote_batch(bid, errors=errs, cancelled=cancelled)
        shutil.rmtree(staging_dir, ignore_errors=True)
        with self.lock:
            s = self.sessions[tid]
            s.pop("_torrent", None)
            if cancelled:
                s["state"] = "cancelled"
                s["workflow_state"] = "cancelled"
                s["current_operation"] = "Cancelled"
            elif success:
                s["state"] = "completed"
                s["workflow_state"] = "transfer_completed"
                s["current_operation"] = "All files transferred; processing handoff complete"
                s["overall_pct"] = 100.0
                s["benchmarks"]["transfer_finished_at"] = time.time()
            else:
                s["state"] = "failed"
                s["workflow_state"] = "failed"
                s["error"] = error or s.get("error") or "Remote download failed"
                s["current_operation"] = s["error"]
            s["updated_at"] = time.time()
        self._persist()
        return self._public(s)

    def cancel(self, tid: str) -> dict:
        with self.lock:
            s = self.sessions.get(tid)
            if not s:
                raise not_found("Transfer session")
            ev = s.get("_cancel")
            if ev:
                ev.set()
            s["state"] = "cancelled"
            s["workflow_state"] = "cancelled"
            s["current_operation"] = "Cancelled"
            s["updated_at"] = time.time()
            bid = s["batch_id"]
            staging_dir = Path(s["_staging"])
        self.ctx.sources.finish_remote_batch(bid, cancelled=True)
        shutil.rmtree(staging_dir, ignore_errors=True)
        self._persist()
        return self._public(s)
