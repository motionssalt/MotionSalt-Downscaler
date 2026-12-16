"""Q7: optional ZIP packaging, 7-Zip compatible splitting and an optional, never automatic, GoFile upload."""
import threading
import time
import zipfile
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from uuid import uuid4

import requests
from requests_toolbelt.multipart.encoder import MultipartEncoder, MultipartEncoderMonitor

from .errors import ApiError, not_found

UPLOAD_URL = "https://upload.gofile.io/uploadfile"
DEFAULT_PART_MB = 900
PACKAGE_DIR = "_packages"
BUF = 1 << 20
RETRIES = 3


class Cancelled(Exception):
    pass


def _normalize_selected(out_root: Path, selected_rel_paths: list[str] | None) -> set[str] | None:
    if selected_rel_paths is None:
        return None
    base = out_root.resolve()
    wanted: set[str] = set()
    for raw in selected_rel_paths:
        rel = str(raw or "").strip().lstrip("/").replace("\\", "/")
        if not rel or ".." in Path(rel).parts:
            continue
        candidate = (base / rel).resolve()
        if candidate != base and base in candidate.parents and candidate.is_file():
            wanted.add(str(candidate.relative_to(base)).replace("\\", "/"))
    return wanted


def source_files(out_root: Path, selected_rel_paths: list[str] | None = None) -> list[Path]:
    all_files = [p for p in sorted(out_root.rglob("*")) if p.is_file() and PACKAGE_DIR not in p.relative_to(out_root).parts]
    wanted = _normalize_selected(out_root, selected_rel_paths)
    if wanted is None:
        return all_files
    return [p for p in all_files if str(p.relative_to(out_root)).replace("\\", "/") in wanted]


def make_zip(out_root: Path, dest: Path, on_bytes=lambda n: None, stop=lambda: False, selected_rel_paths: list[str] | None = None) -> Path:
    """Stored (uncompressed) ZIP keeping the folder structure; video does not compress further."""
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_name(dest.name + ".tmp")
    try:
        with zipfile.ZipFile(tmp, "w", zipfile.ZIP_STORED, allowZip64=True) as z:
            for p in source_files(out_root, selected_rel_paths):
                info = zipfile.ZipInfo.from_file(p, str(p.relative_to(out_root)))
                with z.open(info, "w", force_zip64=True) as w, open(p, "rb") as r:
                    for blk in iter(lambda: r.read(BUF), b""):
                        if stop():
                            raise Cancelled()
                        w.write(blk)
                        on_bytes(len(blk))
        tmp.replace(dest)
    finally:
        tmp.unlink(missing_ok=True)
    return dest


def split_file(path: Path, part_bytes: int, out_dir: Path, stop=lambda: False) -> list[Path]:
    """Byte split into name.001, name.002 ... which 7-Zip and ZArchiver open directly. No split if it fits."""
    size = path.stat().st_size
    if size <= part_bytes:
        return [path]
    out_dir.mkdir(parents=True, exist_ok=True)
    parts = []
    with open(path, "rb") as r:
        for index in range(1, (size + part_bytes - 1) // part_bytes + 1):
            part = out_dir / f"{path.name}.{index:03d}"
            left = part_bytes
            with open(part, "wb") as w:
                while left > 0:
                    if stop():
                        raise Cancelled()
                    blk = r.read(min(BUF, left))
                    if not blk:
                        break
                    w.write(blk)
                    left -= len(blk)
            parts.append(part)
    readme = out_dir / f"{path.name}.README.txt"
    readme.write_text(
        f"{path.name} is split into {len(parts)} parts.\n"
        f"Download every part into one folder, then open {path.name}.001 with 7-Zip or ZArchiver.\n"
    )
    return parts + [readme]


def upload_one(path: Path, token=None, folder=None, on_bytes=lambda n: None, stop=lambda: False) -> dict:
    with open(path, "rb") as f:
        fields = {"file": (path.name, f, "application/octet-stream")}
        if folder:
            fields["folderId"] = folder
        seen = [0]

        def watch(m):
            if stop():
                raise Cancelled()
            on_bytes(m.bytes_read - seen[0])
            seen[0] = m.bytes_read

        body = MultipartEncoderMonitor(MultipartEncoder(fields=fields), watch)
        headers = {"Content-Type": body.content_type}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        res = requests.post(UPLOAD_URL, data=body, headers=headers, timeout=(20, 600))
    try:
        payload = res.json()
    except ValueError:
        raise RuntimeError(f"GoFile returned HTTP {res.status_code} without a readable reply")
    data = payload.get("data") or {}
    if res.status_code != 200 or payload.get("status") != "ok" or not data.get("downloadPage"):
        raise RuntimeError(f"GoFile refused the upload (HTTP {res.status_code}, {payload.get('status')})")
    return data


class PackageManager:
    def __init__(self, ctx):
        self.ctx = ctx
        self.lock = threading.RLock()
        self.tasks: dict[str, dict] = {}
        self.pool = ThreadPoolExecutor(max_workers=1, thread_name_prefix="msd-package")
        self.retry_wait_s = 3.0

    def _public(self, t):
        return {k: (v if k != "parts" else [{a: b for a, b in p.items() if a != "path"} for p in v])
                for k, v in t.items() if not k.startswith("_")}

    def get(self, pid):
        with self.lock:
            if pid not in self.tasks:
                raise not_found("Package")
            return self._public(self.tasks[pid])

    def create(self, job_id: str, zip_it: bool, gofile: bool, part_mb: int = DEFAULT_PART_MB, selected_rel_paths: list[str] | None = None):
        job = self.ctx.jobs.get(job_id)
        if job["state"] in ("running", "queued"):
            raise ApiError(409, "job_active", "Wait for the job to finish before packaging.")
        with self.ctx.jobs.lock:
            out_root = Path(self.ctx.jobs.jobs[job_id]["_out_root"])
        files = source_files(out_root, selected_rel_paths)
        if not files:
            msg = "None of the selected files exist on this runtime." if selected_rel_paths is not None else "This job has no output files."
            raise ApiError(422, "no_outputs", msg)
        if not zip_it and not gofile:
            raise ApiError(422, "nothing_to_do", "Choose ZIP, a temp link, or both.")
        if part_mb < 1:
            raise ApiError(422, "bad_part_size", "The part size must be at least 1 MB.")
        pid = uuid4().hex[:10]
        task = {
            "id": pid, "job_id": job_id, "state": "queued", "stage": "queued", "pct": 0.0, "speed_bps": None,
            "done_bytes": 0, "total_bytes": sum(p.stat().st_size for p in files), "file_count": len(files),
            "source_bytes": (job.get("summary") or {}).get("total_source_bytes"),
            "parts": [], "links": [], "error": None,
            "_zip": zip_it, "_gofile": gofile, "_part": part_mb * 1024 * 1024, "_out": out_root, "_selected": list(selected_rel_paths) if selected_rel_paths is not None else None,
            "_stop": threading.Event(), "_token": None, "_folder": None,
        }
        with self.lock:
            self.tasks[pid] = task
        self.pool.submit(self._run, pid)
        return self.get(pid)

    def cancel(self, pid):
        self.get(pid)
        self.tasks[pid]["_stop"].set()
        return self.get(pid)

    def retry(self, pid):
        with self.lock:
            self.get(pid)
            t = self.tasks[pid]
            if t["state"] not in ("partial", "failed", "cancelled"):
                raise ApiError(409, "not_retryable", "There is nothing to retry.")
            t["_stop"].clear()
            t.update(state="queued", error=None)
        self.pool.submit(self._run, pid)
        return self.get(pid)

    def _progress(self, t, stage, total):
        start = time.monotonic()
        t.update(stage=stage, done_bytes=0, total_bytes=total, pct=0.0, speed_bps=None)

        def add(n):
            t["done_bytes"] += n
            t["pct"] = round(min(100.0, 100.0 * t["done_bytes"] / total), 1) if total else 0.0
            dt = time.monotonic() - start
            t["speed_bps"] = t["done_bytes"] / dt if dt > 0.5 else None

        return add

    def _run(self, pid):
        t = self.tasks[pid]
        stop = t["_stop"].is_set
        t["state"] = "running"
        try:
            if not t["parts"]:
                self._prepare(t, stop)
            if t["_gofile"]:
                self._upload(t, stop)
            failed = [p for p in t["parts"] if p["status"] == "failed"]
            t["state"] = "partial" if failed and len(failed) < len(t["parts"]) else "failed" if failed else "completed"
            t["stage"] = t["state"]
            if failed:
                t["error"] = f"{len(failed)} of {len(t['parts'])} part(s) failed to upload. Local files are kept."
        except Cancelled:
            t.update(state="cancelled", stage="cancelled")
        except OSError:
            t.update(state="failed", stage="failed", error="Could not write the package. The runtime disk may be full.")
        self.ctx.alog.info(f"Packaging {t['state']}", scope="package")

    def _prepare(self, t, stop):
        out = t["_out"]
        pack = out / PACKAGE_DIR
        sel = t.get("_selected")
        files = source_files(out, sel)
        if t["_zip"]:
            add = self._progress(t, "zipping", sum(p.stat().st_size for p in files))
            zip_name = f"MotionSalt-{t['job_id']}-selected.zip" if sel is not None else f"MotionSalt-{t['job_id']}.zip"
            files = [make_zip(out, pack / zip_name, add, stop, selected_rel_paths=sel)]
        parts = []
        for f in files:
            if t["_gofile"] and f.stat().st_size > t["_part"]:
                t.update(stage="splitting")
                parts += split_file(f, t["_part"], pack / "parts", stop)
            else:
                parts.append(f)
        t["parts"] = [{"name": p.name, "size_bytes": p.stat().st_size, "status": "ready", "link": None,
                       "error": None, "path": str(p)} for p in parts]

    def _upload(self, t, stop):
        todo = [p for p in t["parts"] if p["status"] != "uploaded"]
        add = self._progress(t, "uploading", sum(p["size_bytes"] for p in todo))
        for part in todo:
            part.update(status="uploading", error=None)
            for attempt in range(1, RETRIES + 1):
                before = t["done_bytes"]
                try:
                    data = upload_one(Path(part["path"]), t["_token"], t["_folder"], add, stop)
                    t["_token"] = t["_token"] or data.get("guestToken")
                    # Reusing a folder needs a token; only then do the parts share one link.
                    if t["_token"]:
                        t["_folder"] = t["_folder"] or data.get("parentFolder")
                    part.update(status="uploaded", link=data["downloadPage"])
                    if data["downloadPage"] not in t["links"]:
                        t["links"].append(data["downloadPage"])
                    break
                except Cancelled:
                    part["status"] = "ready"
                    raise
                except (requests.RequestException, RuntimeError) as e:
                    t["done_bytes"] = before
                    part["error"] = str(e) if isinstance(e, RuntimeError) else "Network error during upload"
                    if attempt == RETRIES:
                        part["status"] = "failed"
                    elif t["_stop"].wait(self.retry_wait_s * attempt):
                        part["status"] = "ready"
                        raise Cancelled()
