"""Background processing queue for Q5 video downscaling and optional Faster-Whisper AI subtitles."""
from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
import copy
import json
import queue
import os
from pathlib import Path
import shutil
import threading
import time
from uuid import uuid4

from .errors import ApiError, not_found
from .manifest import Manifest, key_for
from .processor import process_video_item

MIN_FREE_DISK_BYTES = 256 * 1024 * 1024


class JobManager:
    def __init__(self, ctx):
        self.ctx = ctx
        self.root = Path(ctx.content_dir) / f"msd-{ctx.session_id}" / "jobs"
        self.root.mkdir(parents=True, exist_ok=True)
        # Outside the per-session folder on purpose: a restarted backend on the same runtime finds it.
        self.manifest = Manifest(Path(ctx.content_dir) / "msd-manifest.json")
        self.lock = threading.RLock()
        self.closed = threading.Event()
        self.pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="msd-jobs")
        self.jobs: dict[str, dict] = {}
        self._cancel_events: dict[str, threading.Event] = {}
        self.state_path = Path(ctx.content_dir) / "msd-jobs-state.json"
        self._load_previous()
        self.cleanup_stale()

    # ---- checkpointing: job records outlive the backend process (not the Colab runtime itself) -------------------
    def _persist(self):
        try:
            with self.lock:
                snap = [{k: v for k, v in j.items() if not k.startswith("_")} for j in list(self.jobs.values())[-30:]]
                for j in snap:
                    j["_out_root"] = j.get("output_dir")
            tmp = self.state_path.with_suffix(".tmp")
            tmp.write_text(json.dumps(snap, default=str))
            os.replace(tmp, self.state_path)
        except Exception as exc:  # noqa: BLE001 - checkpointing must never break a running job
            try:
                self.ctx.alog.warning(f"Could not save job state: {exc}", scope="process")
            except Exception:
                pass

    def _load_previous(self):
        try:
            data = json.loads(self.state_path.read_text())
        except (OSError, ValueError):
            return
        n = 0
        for j in data if isinstance(data, list) else []:
            if not isinstance(j, dict) or "id" not in j:
                continue
            if j.get("state") in ("queued", "running"):
                j["state"] = "interrupted"
                j["finished_at"] = j.get("finished_at") or time.time()
                j["stage"] = {"id": "interrupted", "title": "Interrupted", "index": j.get("counts", {}).get("done", 0), "total": j.get("counts", {}).get("total", 0)}
                j["error"] = {"code": "runtime_restarted",
                              "message": "The backend restarted while this job was running. Videos that were already processed are kept; submit the same links again to continue."}
                n += 1
            j["_items"] = []
            j["_out_root"] = j.get("output_dir") or ""
            j["_work_dir"] = ""
            self.jobs[j["id"]] = j
        if self.jobs:
            self.ctx.alog.warning(f"Recovered {len(self.jobs)} job record(s) from an earlier run ({n} were interrupted).", scope="process")

    def cleanup_stale(self, max_age_s: float = 6 * 3600) -> int:
        """Remove temporary work folders and empty sessions left by earlier runs. Finished outputs are never touched."""
        freed = 0
        base = Path(self.ctx.content_dir)
        mine = f"msd-{self.ctx.session_id}"
        try:
            for d in base.glob("msd-*"):
                if not d.is_dir() or d.name in (mine, "msd-downloads"):
                    continue
                for work in d.glob("jobs/*/work"):
                    freed += sum(f.stat().st_size for f in work.rglob("*") if f.is_file())
                    shutil.rmtree(work, ignore_errors=True)
                has_output = any(f.is_file() for f in d.glob("jobs/*/outputs/**/*"))
                if not has_output and time.time() - d.stat().st_mtime > max_age_s:
                    freed += sum(f.stat().st_size for f in d.rglob("*") if f.is_file())
                    shutil.rmtree(d, ignore_errors=True)
        except OSError:
            pass
        if freed:
            self.ctx.alog.info(f"Cleaned {freed / 1048576:.0f} MB of leftover temporary files.", scope="process")
        return freed

    def close(self):
        self.closed.set()
        self.cancel_all()
        self.pool.shutdown(wait=False, cancel_futures=True)

    def active_job_id(self) -> str | None:
        with self.lock:
            for jid, j in self.jobs.items():
                if j["state"] in ("running", "queued"):
                    return jid
            return None

    def queue_length(self) -> int:
        with self.lock:
            return sum(1 for j in self.jobs.values() if j["state"] in ("running", "queued"))

    def list(self) -> list[dict]:
        with self.lock:
            return [self.get(jid) for jid in reversed(list(self.jobs))]

    def get(self, jid: str) -> dict:
        with self.lock:
            j = self.jobs.get(jid)
            if not j:
                raise not_found("Job")
            return copy.deepcopy({k: v for k, v in j.items() if not k.startswith("_")})

    def delete(self, jid: str):
        with self.lock:
            j = self.jobs.get(jid)
            if not j:
                raise not_found("Job")
            if j["state"] in ("running", "queued"):
                raise ApiError(409, "job_active", "Cancel the active job before deleting its outputs.")
            self.jobs.pop(jid, None)
            self._cancel_events.pop(jid, None)
        shutil.rmtree(self.root / jid, ignore_errors=True)

    def cancel(self, jid: str) -> dict:
        with self.lock:
            j = self.jobs.get(jid)
            if not j:
                raise not_found("Job")
            ev = self._cancel_events.get(jid)
            if ev:
                ev.set()
            if j["state"] == "queued":
                j["state"] = "cancelled"
                j["finished_at"] = time.time()
        self.ctx.alog.warning(f"Cancellation requested for job {jid}", scope="process")
        return self.get(jid)

    def cancel_all(self) -> int:
        count = 0
        with self.lock:
            for jid, j in self.jobs.items():
                if j["state"] in ("running", "queued"):
                    ev = self._cancel_events.get(jid)
                    if ev:
                        ev.set()
                    if j["state"] == "queued":
                        j["state"] = "cancelled"
                        j["finished_at"] = time.time()
                    count += 1
        return count

    def create(self, batch_id: str, config: dict) -> dict:
        items = self.ctx.sources.selected_items(batch_id)
        if not items:
            raise ApiError(422, "none_selected", "Select at least one video to process.")

        jid = uuid4().hex[:12]
        job_dir = self.root / jid
        out_root = job_dir / "outputs"
        work_dir = job_dir / "work"
        out_root.mkdir(parents=True, exist_ok=True)
        work_dir.mkdir(parents=True, exist_ok=True)

        target_label = config.get("target_height", "720p") if config.get("downscale_enabled", True) else "original"
        ai_mode = ((config.get("ai_subtitles") or {}).get("mode") or "off")
        title = f"{len(items)} video(s) · {target_label}" + (f" · AI subs ({ai_mode})" if ai_mode != "off" else "")

        job = {
            "id": jid,
            "batch_id": batch_id,
            "state": "queued",
            "title": title,
            "config": copy.deepcopy(config),
            "current_file": items[0]["filename"],
            "stage": {"id": "queued", "title": "Queued", "index": 0, "total": len(items)},
            "stages": [],
            "progress": {"pct": 0.0, "speed_bps": None, "eta_s": None, "elapsed_s": 0.0},
            "counts": {"done": 0, "total": len(items), "failed": 0, "remaining": len(items)},
            "results": [],
            "summary": {"total_source_bytes": sum(it["probe"]["size_bytes"] for it in items), "total_output_bytes": 0},
            "error": None,
            "output": None,
            "output_dir": str(out_root),
            "created_at": time.time(),
            "finished_at": None,
            "_items": items,
            "_out_root": str(out_root),
            "_work_dir": str(work_dir),
        }
        cancel_ev = threading.Event()
        with self.lock:
            self.jobs[jid] = job
            self._cancel_events[jid] = cancel_ev

        self._persist()
        self.ctx.alog.info(f"Queued processing job: {title}", scope="process")
        self.pool.submit(self._run_job, jid, cancel_ev)
        return self.get(jid)

    # ---- streaming: process each file as soon as it has downloaded -------------------------------------------
    def create_streaming(self, batch_id: str, config: dict, expected: int = 0) -> dict:
        """A job that starts empty and is fed items while downloads are still running."""
        jid = uuid4().hex[:12]
        job_dir = self.root / jid
        out_root = job_dir / "outputs"
        work_dir = job_dir / "work"
        out_root.mkdir(parents=True, exist_ok=True)
        work_dir.mkdir(parents=True, exist_ok=True)
        target_label = config.get("target_height", "720p") if config.get("downscale_enabled", True) else "original"
        ai_mode = ((config.get("ai_subtitles") or {}).get("mode") or "off")
        title = f"Auto-process · {target_label}" + (f" · AI subs ({ai_mode})" if ai_mode != "off" else "")
        job = {
            "id": jid, "batch_id": batch_id, "state": "queued", "streaming": True, "title": title,
            "config": copy.deepcopy(config), "current_file": None,
            "stage": {"id": "queued", "title": "Waiting for the first download", "index": 0, "total": 0},
            "stages": [], "progress": {"pct": 0.0, "speed_bps": None, "eta_s": None, "elapsed_s": 0.0},
            "counts": {"done": 0, "total": expected, "failed": 0, "remaining": expected},
            "results": [], "summary": {"total_source_bytes": 0, "total_output_bytes": 0},
            "error": None, "output": None, "output_dir": str(out_root), "created_at": time.time(), "finished_at": None,
            "_items": [], "_queue": queue.Queue(), "_out_root": str(out_root), "_work_dir": str(work_dir),
        }
        cancel_ev = threading.Event()
        with self.lock:
            self.jobs[jid] = job
            self._cancel_events[jid] = cancel_ev
        self._persist()
        self.ctx.alog.info("Auto-processing is on: each video starts as soon as it has downloaded.", scope="process")
        self.pool.submit(self._run_job, jid, cancel_ev)
        return self.get(jid)

    def feed(self, jid: str, item: dict) -> None:
        with self.lock:
            j = self.jobs.get(jid)
            if not j or j.get("state") in ("cancelled", "failed", "completed"):
                return
            j["_items"].append(item)
            c = j["counts"]
            c["total"] = max(c["total"], len(j["_items"]))
            c["remaining"] = max(0, c["total"] - c["done"] - c["failed"])
            j["summary"]["total_source_bytes"] += int((item.get("probe") or {}).get("size_bytes") or 0)
            q = j["_queue"]
        q.put(item)

    def end_feed(self, jid: str) -> None:
        with self.lock:
            j = self.jobs.get(jid)
            q = j.get("_queue") if j else None
        if q is not None:
            q.put(None)

    def cancel_feed_if_any(self, jid: str) -> None:
        try:
            self.cancel(jid)
        except Exception:
            pass

    def _run_job(self, jid: str, cancel_ev: threading.Event):
        with self.lock:
            job = self.jobs.get(jid)
            if not job or job["state"] == "cancelled":
                return
            job["state"] = "running"
            items = list(job["_items"])
            stream_q = job.get("_queue")
            config = copy.deepcopy(job["config"])
            out_root = Path(job["_out_root"])
            work_dir = Path(job["_work_dir"])

        self.ctx.activity.begin("process", job["title"])
        t0 = time.monotonic()
        nvenc_avail = bool(getattr(self.ctx.setup, "capabilities", {}).get("nvenc", False)) if getattr(self.ctx, "setup", None) else False

        done_cnt = 0
        failed_cnt = 0
        total = len(items)
        results = []

        def _source():
            if stream_q is None:
                yield from items
                return
            while True:
                try:
                    nxt = stream_q.get(timeout=1.0)
                except queue.Empty:
                    if cancel_ev.is_set() or self.closed.is_set():
                        return
                    with self.lock:
                        j = self.jobs.get(jid)
                        if j:
                            j["stage"] = {"id": "waiting", "title": "Waiting for the next download to finish", "index": done_cnt + failed_cnt, "total": j["counts"]["total"]}
                    continue
                if nxt is None:
                    return
                yield nxt

        try:
            for idx, item in enumerate(_source()):
                if cancel_ev.is_set() or self.closed.is_set():
                    break
                if stream_q is not None:
                    with self.lock:
                        total = max(total, job["counts"]["total"])

                # Disk space monitoring before processing next file
                free_bytes = shutil.disk_usage(self.ctx.content_dir).free
                if free_bytes < MIN_FREE_DISK_BYTES:
                    msg = f"Low disk space ({free_bytes / 1048576:.0f} MB free); pausing remaining files."
                    self.ctx.alog.error(msg, scope="process")
                    with self.lock:
                        job["error"] = {"message": msg, "code": "low_disk"}
                    break

                fname = item["filename"]
                with self.lock:
                    job["current_file"] = fname
                    job["stage"] = {
                        "id": "process",
                        "title": f"Processing {idx + 1}/{total}: {fname}",
                        "index": idx + 1,
                        "total": total,
                    }

                item_work = work_dir / f"item_{idx}"
                item_work.mkdir(parents=True, exist_ok=True)

                def on_item_progress(p):
                    item_pct = float(p.get("pct") or 0.0)
                    overall = round(min(99.9, ((idx + item_pct / 100.0) / total) * 100.0), 1)
                    elapsed = round(time.monotonic() - t0, 1)
                    eta = round(elapsed * (100.0 - overall) / overall, 1) if overall > 2.0 else p.get("eta_s")
                    with self.lock:
                        j = self.jobs.get(jid)
                        if j:
                            j["progress"].update({"pct": overall, "eta_s": eta, "elapsed_s": elapsed})
                            if p.get("stage") == "ai_subtitles":
                                j["stage"]["title"] = f"AI Subtitles ({fname}) — {item_pct:.0f}%"
                            else:
                                j["stage"]["title"] = f"Processing ({fname}) — {item_pct:.0f}%"

                key = key_for(item, config)
                reused, why = self.manifest.reuse(key, out_root)
                if why:
                    self.ctx.alog.warning(f"{fname}: {why}", scope="process")

                def files_now():
                    return {str(p.relative_to(out_root)) for p in out_root.rglob("*") if p.is_file()}

                before = files_now()
                try:
                    res = reused or process_video_item(
                        item,
                        config,
                        out_root,
                        item_work,
                        nvenc_available=nvenc_avail,
                        cancel_event=cancel_ev,
                        on_progress=on_item_progress,
                        alog=self.ctx.alog,
                    )
                    if reused:
                        self.ctx.alog.info(f"Skipped {fname}: already finished in an earlier run.", scope="process")
                    else:
                        self.manifest.record(key, out_root, sorted(files_now() - before), res)
                    done_cnt += 1
                    results.append({"status": "ok", **res})
                except ApiError as exc:
                    if exc.code == "cancelled":
                        break
                    failed_cnt += 1
                    results.append({"status": "failed", "item_id": item.get("id"), "source_filename": fname, "error": exc.message, "code": exc.code})
                    self.ctx.alog.error(f"Failed {fname}: {exc.message}", scope="process")
                except Exception as exc:
                    failed_cnt += 1
                    results.append({"status": "failed", "item_id": item.get("id"), "source_filename": fname, "error": str(exc), "code": "process_failed"})
                    self.ctx.alog.error(f"Failed {fname}: {exc}", scope="process", exc=exc)
                finally:
                    shutil.rmtree(item_work, ignore_errors=True)

                with self.lock:
                    j = self.jobs.get(jid)
                    if j:
                        j["counts"] = {
                            "done": done_cnt,
                            "total": total,
                            "failed": failed_cnt,
                            "remaining": max(0, total - (idx + 1)),
                        }
                        j["results"] = list(results)
                        j["summary"]["total_output_bytes"] = sum(
                            r.get("verification", {}).get("output_size_bytes", 0)
                            for r in results
                            if r.get("status") == "ok"
                        )
                        j["progress"]["pct"] = round(100.0 * (idx + 1) / total, 1)
                        j["progress"]["elapsed_s"] = round(time.monotonic() - t0, 1)
                self._persist()
        finally:
            shutil.rmtree(work_dir, ignore_errors=True)
            self.ctx.activity.end("process")

        with self.lock:
            j = self.jobs.get(jid)
            if not j:
                return
            j["finished_at"] = time.time()
            j["progress"]["elapsed_s"] = round(time.monotonic() - t0, 1)
            if stream_q is not None:
                total = len(results)
                j["counts"].update({"total": total, "remaining": 0})
            if cancel_ev.is_set():
                j["state"] = "cancelled"
                j["stage"] = {"id": "cancelled", "title": "Cancelled", "index": done_cnt, "total": total}
            elif done_cnt == 0 and (failed_cnt > 0 or j.get("error") or (stream_q is not None and not results)):
                j["state"] = "failed"
                first_err = next((r.get("error") for r in results if r.get("status") == "failed"), "No video could be downloaded and processed")
                j["error"] = j.get("error") or {"message": first_err, "code": "process_failed"}
                j["stage"] = {"id": "failed", "title": "Failed", "index": done_cnt, "total": total}
            else:
                j["state"] = "completed"
                j["progress"]["pct"] = 100.0
                j["progress"]["eta_s"] = 0.0
                j["stage"] = {"id": "completed", "title": "Completed", "index": total, "total": total}
                ok_res = [r for r in results if r.get("status") == "ok"]
                if len(ok_res) == 1:
                    j["output"] = {
                        "filename": ok_res[0]["output_filename"],
                        "size_bytes": ok_res[0]["verification"]["output_size_bytes"],
                    }
                elif ok_res:
                    j["output"] = {
                        "filename": f"{len(ok_res)} processed video(s)",
                        "size_bytes": j["summary"]["total_output_bytes"],
                    }
        self._persist()
        if j["state"] == "completed":
            self.ctx.alog.success(f"Job complete: {done_cnt} succeeded, {failed_cnt} failed.", scope="process")

    def output_files(self, jid: str) -> list[dict]:
        """List all output video and sidecar files for a completed/partial job."""
        with self.lock:
            j = self.jobs.get(jid)
            if not j:
                raise not_found("Job")
            out_root = Path(j["_out_root"]).resolve()
        if not out_root.exists():
            return []
        out = []
        for p in sorted(out_root.rglob("*")):
            if p.is_file():
                rel = str(p.relative_to(out_root)).replace("\\", "/")
                out.append({"rel_path": rel, "filename": p.name, "size_bytes": p.stat().st_size, "abs_path": str(p)})
        return out
