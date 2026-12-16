"""Selective libtorrent downloader with metadata status, shared-piece accounting, and Clean Download Logger."""
from __future__ import annotations
import base64
import copy
import os
from pathlib import Path
import shutil
import threading
from concurrent.futures import ThreadPoolExecutor
import time
from uuid import uuid4

from . import deps
from .errors import ApiError, busy, not_found
from .media import SUBTITLES, VIDEOS
from .subtitles import match_subtitles

# Bound on first use, never only at import time: Setup installs libtorrent after this module is loaded.
lt = None


def _load_lt():
    """-> None when `lt` is usable, else why the import failed just now."""
    global lt
    if lt is not None:
        return None
    lt, error = deps.load("libtorrent")
    return error


def _fmt_hms(seconds: float) -> str:
    s = max(0, int(seconds))
    return f"{s // 3600:02d}:{(s % 3600) // 60:02d}:{s % 60:02d}"


def _classify_file(path: str) -> str:
    ext = Path(path).suffix.lower()
    if ext in VIDEOS:
        return "video"
    if ext in SUBTITLES:
        return "subtitle"
    return "other"


class TorrentManager:
    def __init__(self, ctx, root_dir: Path | None = None, listen_port: int = 0):
        self.ctx = ctx
        self.root = (root_dir or (Path(ctx.content_dir) / f"msd-{ctx.session_id}" / "torrents")).resolve()
        self.root.mkdir(parents=True, exist_ok=True)
        self.lock = threading.RLock()
        self.closed = threading.Event()
        self.torrents: dict[str, dict] = {}
        self._handles: dict[str, object] = {}
        self._session = None
        self._listen_port = listen_port
        self._poll_thread = None
        self._feeder = ThreadPoolExecutor(max_workers=1, thread_name_prefix="msd-feed")

    def close(self):
        self.closed.set()
        self._feeder.shutdown(wait=False, cancel_futures=True)
        with self.lock:
            sess = self._session
            if sess is not None:
                for tid, h in list(self._handles.items()):
                    try:
                        h.pause()
                        sess.remove_torrent(h)
                    except Exception:
                        pass
                self._handles.clear()
                self._session = None

    def _require_libtorrent(self):
        error = _load_lt()
        if error is None:
            return
        manager = getattr(self.ctx, "deps", None)
        record = manager.items.get("libtorrent", {}) if manager else {}
        if record.get("state") == deps.INSTALLING:
            raise ApiError(503, "dependency_installing", "libtorrent is still installing. Wait for Setup to finish.")
        detail = record.get("error") or error
        raise ApiError(503, "libtorrent_missing",
                       f"libtorrent cannot be imported by the backend ({detail}). Run Setup, then try again.")

    def _require_ack(self, ack: bool):
        if not ack:
            raise ApiError(
                403,
                "torrent_ack_required",
                "Torrent mode requires explicit acknowledgment of Google Colab's restricted-activities policy.",
            )

    def _ensure_session(self):
        self._require_libtorrent()
        with self.lock:
            if self._session is not None:
                return self._session
            settings = {
                "user_agent": "MotionSaltDownscaler/1.0",
                "listen_interfaces": f"0.0.0.0:{self._listen_port}" if self._listen_port else "0.0.0.0:0",
                "upload_rate_limit": 131072,  # generous protocol cap; auto-pauses immediately at 100%
                "enable_dht": not getattr(self.ctx, "allow_private_urls", False),
                "enable_lsd": bool(getattr(self.ctx, "allow_private_urls", False)),
                "enable_upnp": False,
                "enable_natpmp": False,
                "allow_multiple_connections_per_ip": bool(getattr(self.ctx, "allow_private_urls", False)),
            }
            sess = lt.session(settings)
            self._session = sess
            if self._poll_thread is None or not self._poll_thread.is_alive():
                self._poll_thread = threading.Thread(target=self._loop, daemon=True, name="msd-torrent")
                self._poll_thread.start()
            return sess

    def add_torrent_file(self, filename: str, raw_bytes: bytes, *, torrent_ack: bool = False, metadata_timeout_s: float = 60.0) -> dict:
        self._require_ack(torrent_ack)
        self._require_libtorrent()
        try:
            ti = lt.torrent_info(raw_bytes)
        except Exception as exc:
            raise ApiError(422, "invalid_torrent", f"Invalid .torrent file: {exc}") from None
        return self._add_params({"ti": ti, "raw": raw_bytes}, source_label=filename, is_magnet=False, metadata_timeout_s=metadata_timeout_s)

    def add_magnet(self, uri: str, *, torrent_ack: bool = False, metadata_timeout_s: float = 60.0) -> dict:
        self._require_ack(torrent_ack)
        self._require_libtorrent()
        if not uri or not uri.strip().lower().startswith("magnet:?"):
            raise ApiError(422, "invalid_magnet", "Paste a valid magnet:? URI.")
        try:
            params = lt.parse_magnet_uri(uri.strip())
        except Exception as exc:
            raise ApiError(422, "invalid_magnet", f"Invalid magnet URI: {exc}") from None
        return self._add_params({"params": params, "magnet": uri.strip()}, source_label=(params.name or "magnet"), is_magnet=True, metadata_timeout_s=metadata_timeout_s)

    def _add_params(self, spec: dict, *, source_label: str, is_magnet: bool, metadata_timeout_s: float) -> dict:
        sess = self._ensure_session()
        tid = uuid4().hex[:12]
        save_dir = self.root / tid
        save_dir.mkdir(parents=True, exist_ok=True)

        if "params" in spec:
            atp = spec["params"]
        else:
            atp = lt.add_torrent_params()
            atp.ti = spec["ti"]
        atp.save_path = str(save_dir)
        # Never auto-download before user inspects & selects files
        atp.flags |= lt.torrent_flags.default_dont_download
        atp.flags &= ~lt.torrent_flags.auto_managed
        if hasattr(lt.torrent_flags, "upload_mode"):
            atp.flags &= ~lt.torrent_flags.upload_mode

        handle = sess.add_torrent(atp)
        handle.set_upload_limit(131072)
        # Re-assert zero priorities for .torrent with immediate metadata
        if handle.status().has_metadata:
            ti = handle.torrent_file()
            handle.prioritize_files([0] * ti.num_files())

        now = time.time()
        row = {
            "id": tid,
            "name": source_label,
            "is_magnet": is_magnet,
            "save_dir": str(save_dir),
            "status": "resolving_metadata" if not handle.status().has_metadata else "awaiting_selection",
            "metadata": {
                "status": "resolving_metadata" if not handle.status().has_metadata else "ready",
                "name": source_label,
                "tracker_status": "connecting",
                "connected_peers": 0,
                "error": None,
                "elapsed_s": 0.0,
                "timeout_s": max(1.0, float(metadata_timeout_s)),
            },
            "files": [],
            "subtitle_matches": {},
            "unmatched_subtitles": [],
            "selected_indices": [],
            "progress": {
                "pct": 0.0,
                "downloaded_bytes": 0,
                "total_wanted_bytes": 0,
                "shared_piece_overhead_bytes": 0,
                "speed_bps": 0.0,
                "peers": 0,
                "elapsed_s": 0.0,
                "elapsed_hms": "00:00:00",
                "eta_s": None,
                "eta_hms": "--:--:--",
                "current_file": None,
            },
            "error": None,
            "_started_at": now,
            "_dl_started_at": None,
            "_meta_started_at": now,
            "_logged_ready": False,
            "_completed_files": set(),
            "_cancelled": False,
            "_runner_source": ({"magnet": spec["magnet"]} if is_magnet else {"torrent_b64": base64.b64encode(spec["raw"]).decode("ascii")}),
        }
        with self.lock:
            self.torrents[tid] = row
            self._handles[tid] = handle

        self.ctx.alog.info(f"Torrent added: {source_label}", scope="torrent")
        if handle.status().has_metadata:
            self._populate_metadata(tid, handle)
        else:
            handle.resume()
            self.ctx.alog.info("Retrieving torrent metadata...", scope="torrent")
        return self.get(tid)

    def _populate_metadata(self, tid: str, handle):
        ti = handle.torrent_file()
        fs = ti.files()
        num_files = ti.num_files()
        # Ensure all files start at priority 0 (don't download)
        handle.prioritize_files([0] * num_files)

        pad_flag = getattr(lt.file_storage, "flag_pad_file", 1)
        files = []
        videos = []
        subs = []
        for idx in range(num_files):
            if fs.file_flags(idx) & pad_flag:
                continue
            rel = fs.file_path(idx).replace("\\", "/")
            if "/.pad/" in f"/{rel}":
                continue
            sz = int(fs.file_size(idx))
            kind = _classify_file(rel)
            entry = {
                "index": idx,
                "path": rel,
                "filename": os.path.basename(rel),
                "size_bytes": sz,
                "kind": kind,
                "priority": 0,
                "selected": False,
                "downloaded_bytes": 0,
                "pct": 0.0,
                "status": "pending",
                "matched_subtitles": [],
            }
            files.append(entry)
            if kind == "video":
                videos.append(rel)
            elif kind == "subtitle":
                subs.append(rel)

        match_res = match_subtitles(videos, subs)
        by_path = {f["path"]: f for f in files}
        for vpath, sub_list in match_res["matches"].items():
            if vpath in by_path:
                by_path[vpath]["matched_subtitles"] = sub_list

        name = ti.name() or self.torrents[tid]["name"]
        with self.lock:
            row = self.torrents[tid]
            row["name"] = name
            row["_num_raw_files"] = num_files
            row["files"] = files
            row["subtitle_matches"] = match_res["matches"]
            row["unmatched_subtitles"] = match_res["unmatched"]
            row["status"] = "awaiting_selection"
            row["metadata"].update(
                {
                    "status": "ready",
                    "name": name,
                    "error": None,
                    "elapsed_s": round(time.time() - row["_meta_started_at"], 2),
                }
            )
            already = row["_logged_ready"]
            row["_logged_ready"] = True

        if not already:
            self.ctx.alog.success(f"Metadata retrieved: {name}", scope="torrent")
            self.ctx.alog.info(f"Found {len(videos)} video file(s) and {len(subs)} subtitle file(s).", scope="torrent")

    def retry_metadata(self, tid: str, metadata_timeout_s: float | None = None) -> dict:
        with self.lock:
            row = self.torrents.get(tid)
            handle = self._handles.get(tid)
            if not row or not handle:
                raise not_found("Torrent")
            if metadata_timeout_s is not None:
                row["metadata"]["timeout_s"] = max(1.0, float(metadata_timeout_s))
            elif row["metadata"]["timeout_s"] < 30.0:
                row["metadata"]["timeout_s"] = 30.0
            row["status"] = "resolving_metadata"
            row["_meta_started_at"] = time.time()
            row["metadata"].update({"status": "resolving_metadata", "error": None, "elapsed_s": 0.0})
            handle.resume()
            handle.force_reannounce()
        self.ctx.alog.info(f"Retrying metadata retrieval for {row['name']}...", scope="torrent")
        return self.get(tid)

    def dispatch_selected(self, tid: str, video_indices: list[int], *, colab_url: str, auto_process: dict | None = None) -> dict:
        with self.lock:
            row = self.torrents.get(tid)
            if not row:
                raise not_found("Torrent")
            if row["status"] != "awaiting_selection" or row.get("_dispatching"):
                raise ApiError(409, "torrent_not_ready", "Torrent is not ready for a new file selection.")
            by_index = {f["index"]: f for f in row["files"] if f["kind"] == "video"}
            by_path = {f["path"]: f for f in row["files"] if f["kind"] == "subtitle"}
            unique = list(dict.fromkeys(video_indices))
            if not unique or any(i not in by_index for i in unique):
                raise ApiError(422, "invalid_selection", "Select at least one valid video index.")
            videos = [by_index[i] for i in unique]
            subs = {}
            for video in videos:
                for sub in video["matched_subtitles"]:
                    for path in (sub["path"], sub.get("companion")):
                        if path in by_path:
                            f = by_path[path]
                            subs[f["index"]] = f
            # Upload subtitles before any video can enter Colab's streaming processing queue.
            descriptor = {**row["_runner_source"], "files": [
                {k: f[k] for k in ("index", "path", "size_bytes")} for f in [*subs.values(), *videos]
            ]}
            row["_dispatching"] = True
        try:
            result = self.ctx.github.dispatch(urls=[], torrent=descriptor, expected_videos=len(videos),
                                              colab_url=colab_url, transfer_mode="direct_colab", auto_process=auto_process)
        except BaseException:
            with self.lock:
                row["_dispatching"] = False
            raise
        with self.lock:
            row["_dispatching"] = False
            row["status"] = "delegated_to_github"
            row.pop("_runner_source", None)
            handle = self._handles.pop(tid, None)
            if handle is not None:
                self._session.remove_torrent(handle)
        return result

    def select_and_download(self, tid: str, video_indices: list[int], auto_process: dict | None = None) -> dict:
        with self.lock:
            row = self.torrents.get(tid)
            handle = self._handles.get(tid)
            if not row or not handle:
                raise not_found("Torrent")
            if row.get("_dispatching"):
                raise ApiError(409, "github_dispatch_pending", "A GitHub dispatch is already pending.")
            if not handle.status().has_metadata:
                raise ApiError(409, "metadata_pending", "Wait for torrent metadata before selecting files.")
            files = row["files"]
            by_path = {f["path"]: f for f in files}
            by_index = {f["index"]: f for f in files}
            wanted_indices = set()
            selected_videos = []
            for idx in video_indices:
                f = by_index.get(idx)
                if f is None:
                    raise ApiError(422, "invalid_index", f"Invalid file index: {idx}")
                wanted_indices.add(idx)
                selected_videos.append(f)
                for sub_info in f.get("matched_subtitles", []):
                    sp = by_path.get(sub_info["path"])
                    if sp:
                        wanted_indices.add(sp["index"])
                    comp = sub_info.get("companion")
                    if comp and comp in by_path:
                        wanted_indices.add(by_path[comp]["index"])

            if not wanted_indices:
                raise ApiError(422, "none_selected", "Select at least one file to download.")

            num_raw = int(row.get("_num_raw_files") or (max((f["index"] for f in files), default=-1) + 1))
            priorities = [0] * num_raw
            total_wanted = 0
            for f in files:
                idx = f["index"]
                if idx in wanted_indices:
                    prio = 7 if f["kind"] == "subtitle" else 4
                    f["selected"] = True
                    f["priority"] = prio
                    f["status"] = "queued"
                    total_wanted += f["size_bytes"]
                    if 0 <= idx < len(priorities):
                        priorities[idx] = prio
                else:
                    f["selected"] = False
                    f["priority"] = 0
                    f["status"] = "skipped"

            handle.prioritize_files(priorities)
            handle.resume()
            row["selected_indices"] = sorted(wanted_indices)
            row["status"] = "downloading"
            row["_dl_started_at"] = row["_dl_started_at"] or time.time()
            row["progress"]["total_wanted_bytes"] = total_wanted

        if auto_process:
            self._start_auto(tid, [f for f in selected_videos if f["kind"] == "video"], auto_process)
        self.ctx.alog.info(f"Selected {len(selected_videos)} video(s) ({len(wanted_indices)} total file(s)).", scope="torrent")
        self.ctx.alog.info("Downloading selected torrent files...", scope="torrent")
        self._sync_handle_progress(tid, handle)
        return self.get(tid)

    # ---- pipeline: hand every finished video to a processing job while the rest keeps downloading --------------
    def _start_auto(self, tid: str, videos: list[dict], config: dict):
        with self.lock:
            row = self.torrents[tid]
            if row.get("_auto_jid"):
                return
            expected = len(videos)
            if expected == 0:
                return
            bid = self.ctx.sources.begin_torrent_batch(tid, Path(row["save_dir"]), expected)
            job = self.ctx.jobs.create_streaming(bid, config, expected=expected)
            row["_auto_jid"] = job["id"]
            row["_auto_expected"] = expected
            row["_auto_seen"] = set()
            row["_auto_finished"] = 0
            row["auto_job_id"] = job["id"]
        self.ctx.alog.info("Auto-processing is on: each video starts as soon as it has downloaded.", scope="process")

    def _auto_feed(self, tid: str, rel_path: str):
        jid = None
        try:
            with self.lock:
                jid = self.torrents[tid].get("_auto_jid")
            if jid:
                self.ctx.sources.feed_torrent_video(tid, rel_path, jid)
        except Exception as exc:  # noqa: BLE001 - one bad file must not stall the others
            self.ctx.alog.error(f"Could not queue {rel_path} for processing: {exc}", scope="process", exc=exc)
        finally:
            with self.lock:
                row = self.torrents.get(tid)
                if row is not None and jid:
                    row["_auto_finished"] += 1
                    last = row["_auto_finished"] >= row["_auto_expected"]
                else:
                    last = False
            if last:
                self.ctx.jobs.end_feed(jid)

    def pause(self, tid: str) -> dict:
        with self.lock:
            row = self.torrents.get(tid)
            handle = self._handles.get(tid)
            if not row or not handle:
                raise not_found("Torrent")
            handle.pause()
            if row["status"] == "downloading":
                row["status"] = "paused"
        self.ctx.alog.info(f"Paused torrent: {row['name']}", scope="torrent")
        return self.get(tid)

    def resume(self, tid: str) -> dict:
        with self.lock:
            row = self.torrents.get(tid)
            handle = self._handles.get(tid)
            if not row or not handle:
                raise not_found("Torrent")
            handle.resume()
            if row["status"] in ("paused", "error"):
                row["status"] = "downloading"
                row["error"] = None
        self.ctx.alog.info(f"Resumed torrent: {row['name']}", scope="torrent")
        return self.get(tid)

    def cancel(self, tid: str) -> dict:
        with self.lock:
            row = self.torrents.get(tid)
            handle = self._handles.get(tid)
            if not row:
                raise not_found("Torrent")
            if row.get("_dispatching") or row["status"] == "delegated_to_github":
                raise ApiError(409, "github_owned_download", "Manage this download from GitHub Actions in Downloads.")
            row["_cancelled"] = True
            row.pop("_runner_source", None)
            row["status"] = "cancelled"
            if handle and self._session:
                try:
                    handle.pause()
                    self._session.remove_torrent(handle)
                except Exception:
                    pass
                self._handles.pop(tid, None)
        self.ctx.alog.warning(f"Cancelled torrent: {row['name']}", scope="torrent")
        jid = row.get("_auto_jid")
        if jid:
            self.ctx.jobs.cancel_feed_if_any(jid)
        return self.get(tid)

    def add_peer(self, tid: str, host: str, port: int):
        """Allow explicit peer injection (used by tests and optional local peers)."""
        with self.lock:
            handle = self._handles.get(tid)
            if not handle:
                raise not_found("Torrent")
            handle.connect_peer((host, int(port)))

    def list(self) -> list[dict]:
        with self.lock:
            return [self.get(tid) for tid in self.torrents]

    def get(self, tid: str) -> dict:
        with self.lock:
            row = self.torrents.get(tid)
            if not row:
                raise not_found("Torrent")
            return copy.deepcopy({k: v for k, v in row.items() if not k.startswith("_")})

    def selected_ready_paths(self, tid: str) -> list[dict]:
        with self.lock:
            row = self.torrents.get(tid)
            if not row:
                raise not_found("Torrent")
            save_dir = Path(row["save_dir"])
            out = []
            for f in row["files"]:
                if f["selected"] and f["pct"] >= 100.0:
                    p = save_dir / f["path"]
                    if p.is_file():
                        out.append({"path": str(p), "rel_path": f["path"], "kind": f["kind"], "matched_subtitles": f.get("matched_subtitles", [])})
            return out

    def _sync_handle_progress(self, tid: str, handle):
        if not handle.is_valid():
            return
        st = handle.status()
        timeout_msg = None
        err_msg = None
        with self.lock:
            row = self.torrents.get(tid)
            if not row or row["_cancelled"]:
                return
            if getattr(st, "errc", None) and st.errc.value() != 0:
                msg = st.errc.message()
                if row["error"] != msg:
                    row["error"] = msg
                    if row["status"] not in ("cancelled", "completed"):
                        row["status"] = "error"
                    err_msg = f"Torrent error for {row['name']}: {msg}"
            # Update metadata status if still waiting
            if not handle.status().has_metadata:
                elapsed_meta = time.time() - row["_meta_started_at"]
                row["metadata"]["elapsed_s"] = round(elapsed_meta, 1)
                row["metadata"]["connected_peers"] = int(st.num_peers)
                trackers = handle.trackers()
                if trackers:
                    t0 = trackers[0]
                    msg = t0.get("message") or ("working" if st.num_peers > 0 else "contacting tracker")
                    row["metadata"]["tracker_status"] = msg
                if st.name:
                    row["name"] = st.name
                    row["metadata"]["name"] = st.name
                if elapsed_meta >= row["metadata"]["timeout_s"] and row["status"] == "resolving_metadata":
                    row["status"] = "metadata_timeout"
                    row["metadata"]["status"] = "timed_out"
                    timeout_msg = f"Metadata timed out after {int(row['metadata']['timeout_s'])}s"
                    row["metadata"]["error"] = timeout_msg
        if err_msg:
            self.ctx.alog.error(err_msg, scope="torrent")
            return
        if timeout_msg:
            self.ctx.alog.error(timeout_msg, scope="torrent")
            return
        if not handle.status().has_metadata:
            return

        if row["status"] == "resolving_metadata":
            self._populate_metadata(tid, handle)

        # Update selective download progress
        with self.lock:
            row = self.torrents.get(tid)
            if not row or row["status"] not in ("downloading", "paused", "completed"):
                return
            files = row["files"]
            try:
                fp = handle.file_progress(flags=lt.torrent_handle.piece_granularity)
            except Exception:
                fp = handle.file_progress()

            wanted_done = 0
            wanted_total = 0
            shared_overhead = 0
            current_file = None
            speed = float(st.download_rate)
            newly_done = []
            auto_ready = []
            progress_updates = []

            for f in files:
                idx = f["index"]
                raw_done = int(fp[idx]) if idx < len(fp) else 0
                sz = int(f["size_bytes"])
                clamped = min(raw_done, sz)
                if f["selected"]:
                    wanted_total += sz
                    wanted_done += clamped
                    f["downloaded_bytes"] = clamped
                    pct = round(100.0 * clamped / sz, 1) if sz > 0 else 100.0
                    f["pct"] = pct
                    if pct >= 100.0:
                        f["status"] = "completed"
                        if idx not in row["_completed_files"]:
                            row["_completed_files"].add(idx)
                            newly_done.append(f["filename"])
                            if f["kind"] == "video" and row.get("_auto_jid") and idx not in row["_auto_seen"]:
                                row["_auto_seen"].add(idx)
                                auto_ready.append(f["path"])
                    else:
                        f["status"] = "paused" if row["status"] == "paused" else "downloading"
                        if current_file is None and f["kind"] == "video":
                            current_file = {"filename": f["filename"], "pct": pct, "downloaded_bytes": clamped, "size_bytes": sz, "speed_bps": speed}
                        if f["status"] == "downloading":
                            progress_updates.append((f["filename"], pct))
                else:
                    # Unselected files have priority 0; any non-zero bytes come from shared piece boundaries
                    f["downloaded_bytes"] = clamped
                    f["pct"] = round(100.0 * clamped / sz, 1) if sz > 0 else 0.0
                    shared_overhead += clamped

            overall_pct = round(min(100.0, 100.0 * wanted_done / wanted_total), 1) if wanted_total > 0 else 0.0
            elapsed = (time.time() - row["_dl_started_at"]) if row["_dl_started_at"] else 0.0
            eta = round((wanted_total - wanted_done) / speed, 1) if (speed > 0 and wanted_total > wanted_done) else None
            row["progress"].update(
                {
                    "pct": overall_pct,
                    "downloaded_bytes": wanted_done,
                    "total_wanted_bytes": wanted_total,
                    "shared_piece_overhead_bytes": shared_overhead,
                    "speed_bps": speed,
                    "peers": int(st.num_peers),
                    "elapsed_s": round(elapsed, 1),
                    "elapsed_hms": _fmt_hms(elapsed),
                    "eta_s": eta,
                    "eta_hms": _fmt_hms(eta) if eta is not None else "--:--:--",
                    "current_file": current_file,
                }
            )
            just_completed = False
            if wanted_total > 0 and wanted_done >= wanted_total and row["status"] != "completed":
                row["status"] = "completed"
                just_completed = True
                handle.pause()  # download-only: stop seeding immediately

        for rel in auto_ready:
            self._feeder.submit(self._auto_feed, tid, rel)
        for fname in newly_done:
            self.ctx.alog.finish(f"tor:{tid}:{fname}", f"{fname} downloaded", level="SUCCESS", scope="torrent")
        for fname, pct in progress_updates[:2]:
            self.ctx.alog.progress(f"tor:{tid}:{fname}", f"{fname} — {pct:.0f}%", pct=pct, scope="torrent")
        if just_completed:
            self.ctx.alog.success(f"Torrent selection downloaded: {row['name']}", scope="torrent")

    def _loop(self):
        while not self.closed.is_set():
            with self.lock:
                pairs = list(self._handles.items())
            for tid, handle in pairs:
                try:
                    self._sync_handle_progress(tid, handle)
                except Exception as exc:
                    self.ctx.alog.error(f"Torrent sync error: {exc}", scope="torrent", exc=exc)
            self.closed.wait(0.35)
