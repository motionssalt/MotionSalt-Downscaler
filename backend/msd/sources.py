"""Unified input, inspection, and selection manager (HTTP(S), Google Drive, Torrent)."""
from __future__ import annotations
from concurrent.futures import ThreadPoolExecutor
import copy
import hashlib
import os
from pathlib import Path
import shutil
import threading
import time
from uuid import uuid4

from .errors import ApiError, busy, not_found
from .fetcher import download_url
from .media import SUBTITLES, VIDEOS, inspect_video
from .subtitles import match_subtitles


class SourceManager:
    def __init__(self, ctx):
        self.ctx = ctx
        self.root = Path(ctx.content_dir) / f"msd-{ctx.session_id}"
        self.root.mkdir(parents=True, exist_ok=True)
        # Session-independent on purpose: partial downloads survive a backend restart on the same runtime.
        self.dl_root = Path(ctx.content_dir) / "msd-downloads"
        self.dl_root.mkdir(parents=True, exist_ok=True)
        self.lock = threading.RLock()
        self.closed = threading.Event()
        self.pool = ThreadPoolExecutor(max_workers=2, thread_name_prefix="msd-src")
        self.batches: dict[str, dict] = {}
        self._cancel_events: dict[str, threading.Event] = {}

    def close(self):
        self.closed.set()
        for ev in self._cancel_events.values():
            ev.set()
        self.pool.shutdown(wait=False, cancel_futures=True)

    def create_preview(self, *_args, **_kwargs):
        if getattr(self.ctx, "memguard", None) and not self.ctx.memguard.optional_load_allowed():
            raise busy("Memory is tight; optional previews paused")
        return {}

    def shed_optional(self):
        return 0

    def list(self):
        with self.lock:
            return [self.get_batch(bid) for bid in reversed(list(self.batches))]

    def delete(self, bid: str):
        with self.lock:
            b = self.batches.pop(bid, None)
            if not b:
                raise not_found("Batch")
        shutil.rmtree(self.dl_root / bid, ignore_errors=True)
        shutil.rmtree(self.root / "batches" / bid, ignore_errors=True)

    def add_links(self, urls: list[str], connections: int = 4, auto_process: dict | None = None, parallel: int = 1) -> dict:
        clean = [u.strip() for u in urls if u and u.strip()]
        if not clean:
            raise ApiError(422, "empty_links", "Paste at least one HTTP(S) or Google Drive link.")
        parallel = max(1, min(4, int(parallel or 1)))
        free = shutil.disk_usage(self.ctx.content_dir).free
        if free < 512 * 1024 * 1024:
            raise ApiError(507, "low_disk", f"Only {free / 1048576:.0f} MB free on the runtime; free space or reconnect before downloading.")
        # The id (and so the folder) comes from the link set: submitting the same links again after a restart
        # finds the partial files and continues, and submitting them twice at once cannot start two writers.
        bid = hashlib.sha256("\n".join(sorted(clean)).encode()).hexdigest()[:12]
        with self.lock:
            existing = self.batches.get(bid)
            if existing and existing["state"] == "downloading":
                self.ctx.alog.warning("These links are already downloading; showing the running transfer.", scope="http")
                return self.get_batch(bid)
        cancel_ev = threading.Event()
        batch_dir = self.dl_root / bid
        batch_dir.mkdir(parents=True, exist_ok=True)
        batch = {
            "id": bid,
            "source_type": "links",
            "state": "downloading",
            "urls": clean,
            "connections": max(1, min(16, int(connections))),
            "parallel": parallel,
            "items": [],
            "unmatched_subtitles": [],
            "ambiguous_subtitles": [],
            "errors": [],
            "progress": {"done_links": 0, "total_links": len(clean), "current_file": None, "pct": 0.0, "speed_bps": 0.0, "files": []},
            "created_at": time.time(),
            "_dir": str(batch_dir),
        }
        if auto_process:
            job = self.ctx.jobs.create_streaming(bid, auto_process, expected=len(clean))
            batch["auto_process"] = True
            batch["job_id"] = job["id"]
        with self.lock:
            self.batches[bid] = batch
            self._cancel_events[bid] = cancel_ev
        self.ctx.alog.info(f"Queued {len(clean)} link(s) for download", scope="http")
        self.pool.submit(self._run_links_batch, bid, clean, batch_dir, batch["connections"], cancel_ev)
        return self.get_batch(bid)

    def _file_row(self, bid: str, key: str, **fields):
        with self.lock:
            b = self.batches.get(bid)
            if not b:
                return
            rows = b["progress"]["files"]
            row = next((r for r in rows if r["key"] == key), None)
            if row is None:
                row = {"key": key, "filename": key, "state": "waiting", "pct": 0.0, "bytes": 0, "total_bytes": None, "speed_bps": 0.0}
                rows.append(row)
            row.update(fields)

    def _run_links_batch(self, bid: str, urls: list[str], batch_dir: Path, connections: int, cancel_ev: threading.Event):
        downloaded_files: list[Path] = []
        errors: list[dict] = []
        glock = threading.Lock()
        with self.lock:
            b0 = self.batches.get(bid) or {}
            streaming_job = b0.get("job_id") if b0.get("auto_process") else None
            parallel = int(b0.get("parallel") or 1)
        done_count = [0]

        def one(idx_url):
            idx, url = idx_url
            if cancel_ev.is_set() or self.closed.is_set():
                return
            key = f"#{idx + 1}"
            self._file_row(bid, key, filename=url.rsplit("/", 1)[-1][:80] or key, state="downloading")

            def on_p(p):
                self._file_row(bid, key, filename=p["filename"], state="downloading", pct=p["pct"], bytes=p.get("bytes", 0),
                               total_bytes=p.get("total"), speed_bps=p["speed_bps"])
                with self.lock:
                    b = self.batches.get(bid)
                    if b:
                        files = b["progress"]["files"]
                        b["progress"].update({
                            "current_file": p["filename"], "pct": p["pct"], "speed_bps": sum(r["speed_bps"] or 0 for r in files if r["state"] == "downloading"),
                            "bytes": p.get("bytes"), "total_bytes": p.get("total"),
                        })
            try:
                res = download_url(url, batch_dir, connections=connections, allow_private=getattr(self.ctx, "allow_private_urls", False),
                                   cancel_event=cancel_ev, on_progress=on_p, alog=self.ctx.alog)
                new_files = [Path(p) for p in res["extracted"]] if res["extracted"] else [Path(res["path"])]
                self._file_row(bid, key, filename=res["filename"], state="downloaded", pct=100.0, speed_bps=0.0)
                with glock:
                    downloaded_files.extend(new_files)
                    snapshot = list(downloaded_files)
                if streaming_job:
                    self._stream_files(bid, batch_dir, snapshot, new_files, errors, streaming_job)
            except ApiError as exc:
                with glock:
                    errors.append({"url": url, "message": exc.message, "code": exc.code})
                self._file_row(bid, key, state="failed", error=exc.message)
                self.ctx.alog.error(f"Link failed: {exc.message}", scope="http", detail=url)
            except Exception as exc:
                with glock:
                    errors.append({"url": url, "message": str(exc), "code": "download_failed"})
                self._file_row(bid, key, state="failed", error=str(exc))
                self.ctx.alog.error(f"Link failed: {exc}", scope="http", exc=exc)
            with self.lock:
                done_count[0] += 1
                if bid in self.batches:
                    self.batches[bid]["progress"]["done_links"] = done_count[0]

        if parallel > 1 and len(urls) > 1:
            with ThreadPoolExecutor(max_workers=parallel, thread_name_prefix="msd-dl") as ex:
                list(ex.map(one, list(enumerate(urls))))
        else:
            for pair in enumerate(urls):
                one(pair)

        if streaming_job:
            self._finish_streaming(bid, errors, streaming_job)
        else:
            self._finalize_batch_files(bid, batch_dir, downloaded_files, errors, source_type="links")

    def _stream_files(self, bid, root_dir: Path, all_files: list[Path], new_files: list[Path], errors: list[dict], jid: str, source_type: str = "links"):
        """Inspect freshly downloaded files, add them to the batch, and hand each video to the running job."""
        sub_paths = [p for p in all_files if p.suffix.lower() in SUBTITLES and p.is_file()]
        vid_paths = [p for p in new_files if p.suffix.lower() in VIDEOS and p.is_file()]
        if not vid_paths:
            return
        rel = lambda p: str(p.relative_to(root_dir)).replace("\\", "/")
        sub_rels = [rel(p) for p in sub_paths]
        sub_map = {rel(p): str(p) for p in sub_paths}
        matched = match_subtitles([rel(p) for p in vid_paths], sub_rels)
        for p in vid_paths:
            r = rel(p)
            try:
                probe = inspect_video(p)
            except ApiError as exc:
                errors.append({"file": r, "message": exc.message, "code": exc.code})
                self.ctx.alog.warning(f"Skipped {p.name}: {exc.message}", scope="inspect")
                continue
            ext_subs = [
                {**m, "filename": os.path.basename(m["path"]), "abs_path": sub_map.get(m["path"]),
                 "companion_abs_path": sub_map.get(m.get("companion")) if m.get("companion") else None}
                for m in matched["matches"].get(r, [])
            ]
            item = {"id": uuid4().hex[:10], "filename": p.name, "rel_path": r, "abs_path": str(p), "source_type": source_type,
                    "selected": True, "probe": probe, "external_subtitles": ext_subs}
            with self.lock:
                b = self.batches.get(bid)
                if b is not None:
                    b["items"].append(item)
            self.ctx.alog.info(f"{p.name} downloaded; processing starts now while the next download continues.", scope="process")
            self.ctx.jobs.feed(jid, item)

    def begin_torrent_batch(self, tid: str, save_dir: Path, total: int) -> str:
        """Create the (initially empty) batch that receives torrent videos as each one finishes."""
        bid = f"tor-{tid}"
        with self.lock:
            self.batches.setdefault(bid, {
                "id": bid, "source_type": "torrent", "torrent_id": tid, "state": "inspecting", "items": [],
                "unmatched_subtitles": [], "ambiguous_subtitles": [], "errors": [],
                "progress": {"done_links": 0, "total_links": total, "pct": 0.0},
                "created_at": time.time(), "_dir": str(save_dir),
            })
        return bid

    def feed_torrent_video(self, tid: str, rel_path: str, jid: str) -> bool:
        """Inspect one finished torrent video and hand it to the running job. Returns False if it was rejected."""
        tor = self.ctx.torrents.get(tid)
        save_dir = Path(tor["save_dir"])
        subs = [save_dir / f["path"] for f in tor["files"]
                if f["kind"] == "subtitle" and f["selected"] and f["pct"] >= 100.0 and (save_dir / f["path"]).is_file()]
        errors: list[dict] = []
        bid = self.begin_torrent_batch(tid, save_dir, 0)
        before = len(self.batches[bid]["items"])
        self._stream_files(bid, save_dir, subs, [save_dir / rel_path], errors, jid, source_type="torrent")
        with self.lock:
            b = self.batches[bid]
            b["errors"].extend(errors)
            b["progress"]["done_links"] += 1
            ok = len(b["items"]) > before
            b["state"] = "ready" if b["items"] else b["state"]
        return ok

    def begin_remote_batch(self, transfer_id: str, save_dir: Path, expected: int = 0, auto_process: dict | None = None, source_type: str = "github_actions") -> tuple[str, str | None]:
        """Create a batch fed by a remote downloader (e.g. GitHub Actions) as each verified file lands."""
        bid = f"gh-{transfer_id}"
        save_dir.mkdir(parents=True, exist_ok=True)
        job_id = None
        if auto_process is not None:
            job = self.ctx.jobs.create_streaming(bid, auto_process, expected=max(0, int(expected)))
            job_id = job["id"]
        with self.lock:
            self.batches[bid] = {
                "id": bid,
                "source_type": source_type,
                "transfer_id": transfer_id,
                "state": "downloading",
                "items": [],
                "unmatched_subtitles": [],
                "ambiguous_subtitles": [],
                "errors": [],
                "progress": {"done_links": 0, "total_links": max(0, int(expected)), "current_file": None, "pct": 0.0, "speed_bps": 0.0, "files": []},
                "auto_process": bool(auto_process is not None),
                "job_id": job_id,
                "created_at": time.time(),
                "_dir": str(save_dir),
            }
        return bid, job_id

    def ingest_remote_file(self, bid: str, local_path: Path, rel_path: str | None = None, source_type: str = "github_actions") -> dict | None:
        """Validate one transferred file on disk, add to the batch, and feed into Colab's processing queue immediately."""
        with self.lock:
            b = self.batches.get(bid)
            if not b:
                raise not_found("Batch")
            root_dir = Path(b["_dir"]).resolve()
            jid = b.get("job_id") if b.get("auto_process") else None
        target = local_path.resolve()
        if target != root_dir and root_dir not in target.parents:
            raise ApiError(400, "invalid_path", "File path escapes batch directory.")
        if not target.is_file():
            raise not_found("File")
        ext = target.suffix.lower()
        rel = (rel_path or str(target.relative_to(root_dir))).replace("\\", "/")
        if ext in SUBTITLES:
            return None
        if ext not in VIDEOS:
            raise ApiError(422, "not_media", f"{target.name} is not a supported video format.")
        subs = [p for p in root_dir.rglob("*") if p.is_file() and p.suffix.lower() in SUBTITLES]
        errors: list[dict] = []
        before_items = []
        with self.lock:
            before_items = list(self.batches[bid]["items"])
        if any(it.get("rel_path") == rel for it in before_items):
            return next(it for it in before_items if it.get("rel_path") == rel)
        probe = inspect_video(target)
        sub_rels = [str(p.relative_to(root_dir)).replace("\\", "/") for p in subs]
        sub_map = {str(p.relative_to(root_dir)).replace("\\", "/"): str(p) for p in subs}
        matched = match_subtitles([rel], sub_rels)
        ext_subs = [
            {**m, "filename": os.path.basename(m["path"]), "abs_path": sub_map.get(m["path"]),
             "companion_abs_path": sub_map.get(m.get("companion")) if m.get("companion") else None}
            for m in matched["matches"].get(rel, [])
        ]
        item = {
            "id": uuid4().hex[:10],
            "filename": target.name,
            "rel_path": rel,
            "abs_path": str(target),
            "source_type": source_type,
            "selected": True,
            "probe": probe,
            "external_subtitles": ext_subs,
        }
        with self.lock:
            b = self.batches[bid]
            b["items"].append(item)
            b["progress"]["done_links"] = len(b["items"])
            tot = max(b["progress"].get("total_links") or 0, len(b["items"]))
            b["progress"]["total_links"] = tot
            b["progress"]["current_file"] = target.name
            b["progress"]["pct"] = round(100.0 * len(b["items"]) / tot, 1) if tot else 100.0
            b["errors"].extend(errors)
        self.ctx.alog.info(f"Verified {target.name} from GitHub transfer; ready for processing.", scope="process")
        if jid:
            self.ctx.jobs.feed(jid, item)
        return item

    def finish_remote_batch(self, bid: str, errors: list[dict] | None = None, cancelled: bool = False) -> dict:
        with self.lock:
            b = self.batches.get(bid)
            if not b:
                raise not_found("Batch")
            jid = b.get("job_id") if b.get("auto_process") else None
            if errors:
                b["errors"].extend(errors)
        if cancelled and jid:
            self.ctx.jobs.cancel_feed_if_any(jid)
        elif jid:
            self.ctx.jobs.end_feed(jid)
        with self.lock:
            b = self.batches[bid]
            if cancelled:
                b["state"] = "cancelled"
            elif b["items"]:
                b["state"] = "ready"
            elif b["errors"]:
                b["state"] = "failed"
            else:
                b["state"] = "empty"
            b["progress"]["pct"] = 100.0
        return self.get_batch(bid)

    def _finish_streaming(self, bid: str, errors: list[dict], jid: str):
        self.ctx.jobs.end_feed(jid)
        with self.lock:
            b = self.batches.get(bid)
            if b is not None:
                b["errors"] = errors
                b["state"] = "ready" if b["items"] else ("failed" if errors else "empty")
                b["progress"]["pct"] = 100.0

    def import_torrent_selection(self, tid: str) -> dict:
        tor = self.ctx.torrents.get(tid)
        if tor["status"] != "completed":
            raise ApiError(409, "torrent_not_ready", "Wait for selected torrent files to finish downloading.")
        save_dir = Path(tor["save_dir"])
        files = [save_dir / f["path"] for f in tor["files"] if f["selected"] and (save_dir / f["path"]).is_file()]
        bid = f"tor-{tid}"
        with self.lock:
            self.batches[bid] = {
                "id": bid,
                "source_type": "torrent",
                "torrent_id": tid,
                "state": "inspecting",
                "items": [],
                "unmatched_subtitles": [],
                "ambiguous_subtitles": [],
                "errors": [],
                "progress": {"done_links": len(files), "total_links": len(files), "pct": 100.0},
                "created_at": time.time(),
                "_dir": str(save_dir),
            }
        self._finalize_batch_files(bid, save_dir, files, [], source_type="torrent")
        return self.get_batch(bid)

    def _finalize_batch_files(self, bid: str, root_dir: Path, files: list[Path], errors: list[dict], source_type: str):
        videos = []
        subs = []
        for p in files:
            if not p.is_file():
                continue
            rel = str(p.relative_to(root_dir)).replace("\\", "/")
            ext = p.suffix.lower()
            if ext in VIDEOS:
                videos.append((rel, p))
            elif ext in SUBTITLES:
                subs.append((rel, p))

        sub_rels = [rel for rel, _ in subs]
        vid_rels = [rel for rel, _ in videos]
        sub_map = {rel: str(p) for rel, p in subs}
        matched = match_subtitles(vid_rels, sub_rels)

        items = []
        for rel, p in videos:
            try:
                probe = inspect_video(p)
                ext_subs = []
                for m in matched["matches"].get(rel, []):
                    ext_subs.append({**m, "filename": os.path.basename(m["path"]), "abs_path": sub_map.get(m["path"]), "companion_abs_path": sub_map.get(m.get("companion")) if m.get("companion") else None})
                items.append({
                    "id": uuid4().hex[:10],
                    "filename": p.name,
                    "rel_path": rel,
                    "abs_path": str(p),
                    "source_type": source_type,
                    "selected": True,
                    "probe": probe,
                    "external_subtitles": ext_subs,
                })
            except ApiError as exc:
                errors.append({"file": rel, "message": exc.message, "code": exc.code})
                self.ctx.alog.warning(f"Skipped non-video file {p.name}: {exc.message}", scope="inspect")

        with self.lock:
            b = self.batches.get(bid)
            if not b:
                return
            b["items"] = items
            b["unmatched_subtitles"] = matched["unmatched"]
            b["ambiguous_subtitles"] = matched["ambiguous"]
            b["errors"] = errors
            b["state"] = "ready" if items else ("failed" if errors else "empty")
            b["progress"]["pct"] = 100.0
        self.ctx.alog.success(f"Inspected {len(items)} video(s) with FFprobe", scope="inspect")

    def select_items(self, bid: str, *, selected_ids: list[str] | None = None, select_all: bool | None = None) -> dict:
        with self.lock:
            b = self.batches.get(bid)
            if not b:
                raise not_found("Batch")
            if select_all is not None:
                for it in b["items"]:
                    it["selected"] = bool(select_all)
            elif selected_ids is not None:
                wanted = set(selected_ids)
                for it in b["items"]:
                    it["selected"] = it["id"] in wanted
            return self.get_batch(bid)

    def cancel_batch(self, bid: str) -> dict:
        with self.lock:
            b = self.batches.get(bid)
            if not b:
                raise not_found("Batch")
            ev = self._cancel_events.get(bid)
            if ev:
                ev.set()
            if b["state"] in ("downloading", "inspecting"):
                b["state"] = "cancelled"
        jid = b.get("job_id")
        if jid:
            self.ctx.jobs.cancel_feed_if_any(jid)
        self.ctx.alog.warning(f"Cancelled download batch {bid}", scope="http")
        return self.get_batch(bid)

    def get_batch(self, bid: str) -> dict:
        with self.lock:
            b = self.batches.get(bid)
            if not b:
                raise not_found("Batch")
            out = copy.deepcopy({k: v for k, v in b.items() if not k.startswith("_")})
            selected = [it for it in out["items"] if it.get("selected")]
            out["selection"] = {
                "selected_count": len(selected),
                "total_count": len(out["items"]),
                "selected_bytes": sum(it["probe"]["size_bytes"] for it in selected),
                "total_bytes": sum(it["probe"]["size_bytes"] for it in out["items"]),
            }
            return out

    def selected_items(self, bid: str) -> list[dict]:
        with self.lock:
            b = self.batches.get(bid)
            if not b:
                raise not_found("Batch")
            return [copy.deepcopy(it) for it in b["items"] if it.get("selected")]
