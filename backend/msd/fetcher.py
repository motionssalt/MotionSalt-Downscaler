"""Multi-connection HTTP(S) & Google Drive downloader with resume, HTML rejection, and safe ZIP extraction."""
from concurrent.futures import ThreadPoolExecutor
from html.parser import HTMLParser
import json
import os
from pathlib import Path
import re
import threading
import time
from urllib.parse import parse_qs, unquote, urlencode, urlsplit
import zipfile

from .errors import ApiError
from .media import SUBTITLES, VIDEOS, direct_response, drive_link, looks_like_html

CHUNK_SIZE = 256 * 1024
MIN_SPLIT_BYTES = 2 * 1024 * 1024
ALLOWED_MEDIA_EXTS = VIDEOS | SUBTITLES | {".zip"}


class _DriveFormParser(HTMLParser):
    def __init__(self):
        super().__init__()
        self.action = None
        self.fields = {}

    def handle_starttag(self, tag, attrs):
        d = dict(attrs)
        if tag == "form" and d.get("action"):
            self.action = d["action"]
        elif tag == "input" and d.get("name"):
            self.fields[d["name"]] = d.get("value", "")


def _filename_from_headers(headers: dict, url: str, fallback: str = "download.bin") -> str:
    cd = headers.get("Content-Disposition") or headers.get("content-disposition") or ""
    m = re.search(r"filename\*=UTF-8''([^;\r\n]+)", cd, re.I)
    if m:
        name = unquote(m.group(1)).strip().strip('"')
    else:
        m2 = re.search(r'filename="?([^";\r\n]+)"?', cd, re.I)
        if m2:
            name = m2.group(1).strip()
        else:
            path_name = unquote(Path(urlsplit(url).path).name)
            name = path_name or fallback
    name = os.path.basename(name.replace("\\", "/")).strip()
    return name or fallback


def _resolve_drive_confirm(html_bytes: bytes, current_url: str) -> str | None:
    text = html_bytes.decode("utf-8", errors="ignore")
    parser = _DriveFormParser()
    parser.feed(text)
    if parser.action and "confirm" in parser.fields:
        return parser.action + ("&" if "?" in parser.action else "?") + urlencode(parser.fields)
    m = re.search(r'href="([^"]*export=download[^"]*confirm=[^"&]+[^"]*)"', text)
    if m:
        return m.group(1).replace("&amp;", "&")
    m2 = re.search(r'confirm=([0-9A-Za-z_\-]+)', text)
    if m2:
        u = urlsplit(current_url)
        q = {k: v[0] for k, v in parse_qs(u.query).items()}
        q["confirm"] = m2.group(1)
        return f"{u.scheme}://{u.netloc}{u.path}?{urlencode(q)}"
    return None


def safe_extract_zip(zip_path: Path, dest_dir: Path) -> list[Path]:
    extracted = []
    dest_root = dest_dir.resolve()
    with zipfile.ZipFile(zip_path) as zf:
        for info in zf.infolist():
            if info.is_dir():
                continue
            rel = Path(info.filename.replace("\\", "/"))
            if rel.is_absolute() or ".." in rel.parts:
                raise ApiError(422, "unsafe_zip", f"Unsafe path inside ZIP: {info.filename}")
            target = (dest_root / rel).resolve()
            if not str(target).startswith(str(dest_root) + os.sep):
                raise ApiError(422, "unsafe_zip", f"Unsafe path inside ZIP: {info.filename}")
            target.parent.mkdir(parents=True, exist_ok=True)
            with zf.open(info) as src, target.open("wb") as out:
                while True:
                    buf = src.read(CHUNK_SIZE)
                    if not buf:
                        break
                    out.write(buf)
            extracted.append(target)
    return extracted


def download_url(
    url: str,
    dest_dir: Path,
    *,
    connections: int = 4,
    allow_private: bool = False,
    cancel_event: threading.Event | None = None,
    on_progress=None,
    alog=None,
) -> dict:
    """Download an HTTP(S) or public Google Drive file with multi-connection range requests & resume."""
    dest_dir.mkdir(parents=True, exist_ok=True)
    canonical, is_drive = drive_link(url)
    connections = max(1, min(16, int(connections)))
    scope = "gdrive" if is_drive else "http"
    label = Path(urlsplit(canonical).path).name or urlsplit(canonical).hostname or "link"

    if alog:
        alog.info(f"Probing {label}...", scope=scope)

    # Probe headers + initial bytes (for Drive interstitial or HTML rejection)
    total_size = None
    accept_ranges = False
    final_url = canonical
    filename = None

    for attempt in range(2):
        with direct_response(final_url, method="GET", headers={"Range": "bytes=0-4095"}, allow_private=allow_private) as (resp, eff_url):
            final_url = eff_url
            if resp.status >= 400:
                raise ApiError(422, "download_failed", f"Server returned HTTP {resp.status} for {label}.")
            ct = resp.headers.get("Content-Type", "")
            head = resp.read(4096)
            if looks_like_html(ct, head):
                if is_drive and attempt == 0:
                    more = head + resp.read(131072)
                    nxt = _resolve_drive_confirm(more, final_url)
                    if nxt:
                        final_url = nxt
                        continue
                raise ApiError(422, "not_media", "The link returned an HTML page instead of a media, subtitle, or ZIP file.")
            cr = resp.headers.get("Content-Range")
            if cr and "/" in cr:
                try:
                    total_size = int(cr.rsplit("/", 1)[1])
                    accept_ranges = True
                except ValueError:
                    total_size = None
            elif resp.status == 200 and resp.headers.get("Content-Length"):
                try:
                    total_size = int(resp.headers["Content-Length"])
                except ValueError:
                    total_size = None
            if resp.headers.get("Accept-Ranges", "").lower() == "bytes":
                accept_ranges = True
            filename = _filename_from_headers(resp.headers, final_url, fallback=f"{scope}_file.bin")
            break

    target = dest_dir / filename
    part = dest_dir / f"{filename}.part"
    t_start = time.monotonic()

    if total_size and target.is_file() and target.stat().st_size == total_size and not part.exists():
        # Finished by an earlier run (for example before the backend restarted): do not fetch it again.
        if alog:
            alog.success(f"{filename} is already downloaded ({total_size / 1048576:.1f} MB); skipping.", scope=scope)
        if on_progress:
            on_progress({"filename": filename, "pct": 100.0, "speed_bps": 0.0, "bytes": total_size, "total": total_size})
        return _finish_download(target, filename, scope, dest_dir, 1, alog, resumed=True)

    if alog:
        alog.info(f"Downloading {filename}" + (f" ({total_size / 1048576:.1f} MB)" if total_size else ""), scope=scope)

    if accept_ranges and total_size and total_size >= MIN_SPLIT_BYTES and connections > 1:
        _download_segmented(
            final_url,
            part,
            total_size,
            connections=connections,
            allow_private=allow_private,
            cancel_event=cancel_event,
            on_progress=lambda done, tot, spd: _emit_progress(done, tot, spd, filename, scope, on_progress, alog),
        )
    else:
        _download_single(
            final_url,
            part,
            total_size,
            accept_ranges=accept_ranges,
            allow_private=allow_private,
            cancel_event=cancel_event,
            on_progress=lambda done, tot, spd: _emit_progress(done, tot, spd, filename, scope, on_progress, alog),
        )

    size_on_disk = part.stat().st_size if part.exists() else 0
    if total_size and size_on_disk != total_size:
        # Integrity gate: a short or oversized file must never reach the processing queue.
        part.unlink(missing_ok=True)
        Path(str(part) + ".seg.json").unlink(missing_ok=True)
        raise ApiError(422, "download_failed", f"{filename}: received {size_on_disk} bytes but expected {total_size}. Try again.")
    part.replace(target)
    Path(str(part) + ".seg.json").unlink(missing_ok=True)
    elapsed = max(0.01, time.monotonic() - t_start)
    used = connections if (accept_ranges and total_size and total_size >= MIN_SPLIT_BYTES and connections > 1) else 1
    if alog:
        alog.finish(f"dl:{filename}", f"{filename} downloaded ({target.stat().st_size / 1048576:.2f} MB in {elapsed:.1f}s, {used} connection(s))", level="SUCCESS", scope=scope)
    return _finish_download(target, filename, scope, dest_dir, used, alog)


def _finish_download(target: Path, filename: str, scope: str, dest_dir: Path, used: int, alog, resumed: bool = False) -> dict:
    size_bytes = target.stat().st_size
    extracted = []
    if target.suffix.lower() == ".zip":
        if alog:
            alog.info(f"Extracting archive {filename}...", scope=scope)
        extracted = safe_extract_zip(target, dest_dir / target.stem)
        if alog:
            alog.success(f"Extracted {len(extracted)} file(s) from {filename}", scope=scope)
    return {
        "filename": filename,
        "path": str(target),
        "size_bytes": size_bytes,
        "source_type": scope,
        "connections_used": used,
        "extracted": [str(p) for p in extracted],
        "reused": resumed,
    }


def _emit_progress(done, total, speed_bps, filename, scope, on_progress, alog):
    pct = round(min(100.0, 100.0 * done / total), 1) if total and total > 0 else None
    eta = round((total - done) / speed_bps, 1) if (total and total > done and speed_bps and speed_bps > 0) else None
    if on_progress:
        on_progress({"bytes": done, "total": total, "pct": pct, "speed_bps": speed_bps, "eta_s": eta, "filename": filename})
    if alog:
        if pct is not None:
            alog.progress(f"dl:{filename}", f"{filename} — {pct:.0f}% ({speed_bps / 1048576:.1f} MB/s)", pct=pct, scope=scope)
        else:
            alog.progress(f"dl:{filename}", f"{filename} — {done / 1048576:.1f} MB ({speed_bps / 1048576:.1f} MB/s)", pct=None, scope=scope)


def _download_single(url, part: Path, total_size: int | None, *, accept_ranges: bool, allow_private: bool, cancel_event, on_progress):
    offset = part.stat().st_size if (accept_ranges and part.exists()) else 0
    if total_size and offset > total_size:
        offset = 0
    if total_size and offset == total_size:
        if on_progress:
            on_progress(offset, total_size, 0.0)
        return
    headers = {"Range": f"bytes={offset}-"} if offset > 0 else {}
    mode = "ab" if offset > 0 else "wb"
    done = offset
    t0 = time.monotonic()
    with direct_response(url, headers=headers, allow_private=allow_private, timeout_s=45.0) as (resp, _):
        if offset > 0 and resp.status != 206:
            offset = 0
            done = 0
            mode = "wb"
        if resp.status >= 400:
            raise ApiError(422, "download_failed", f"Download failed with HTTP {resp.status}")
        ct = resp.headers.get("Content-Type", "")
        with part.open(mode) as out:
            first = True
            while True:
                if cancel_event and cancel_event.is_set():
                    raise ApiError(499, "cancelled", "Download cancelled.")
                buf = resp.read(CHUNK_SIZE)
                if not buf:
                    break
                if first and offset == 0:
                    first = False
                    if looks_like_html(ct, buf):
                        raise ApiError(422, "not_media", "The link returned HTML instead of media.")
                out.write(buf)
                done += len(buf)
                if on_progress:
                    spd = (done - offset) / max(0.05, time.monotonic() - t0)
                    on_progress(done, total_size, spd)


def _download_segmented(url, part: Path, total_size: int, *, connections: int, allow_private: bool, cancel_event, on_progress):
    seg_meta_path = Path(str(part) + ".seg.json")
    ranges = None
    cursors = None
    if part.exists() and part.stat().st_size == total_size and seg_meta_path.exists():
        try:
            meta = json.loads(seg_meta_path.read_text())
            if meta.get("total_size") == total_size and meta.get("ranges"):
                ranges = [(int(r["start"]), int(r["end"])) for r in meta["ranges"]]
                cursors = [int(r["cur"]) for r in meta["ranges"]]
        except Exception:
            ranges = None
            cursors = None

    if ranges is None:
        with part.open("wb") as f:
            f.truncate(total_size)
        seg_size = (total_size + connections - 1) // connections
        ranges = []
        cursors = []
        for i in range(connections):
            start = i * seg_size
            end = min(total_size - 1, (i + 1) * seg_size - 1)
            if start <= end:
                ranges.append((start, end))
                cursors.append(start)

    already_done = sum(max(0, cursors[i] - ranges[i][0]) for i in range(len(ranges)))
    lock = threading.Lock()
    done_total = [already_done]
    t0 = time.monotonic()
    last_save = [time.monotonic()]

    def _save_meta(force: bool = False):
        now = time.monotonic()
        if not force and now - last_save[0] < 0.4:
            return
        last_save[0] = now
        payload = {
            "total_size": total_size,
            "ranges": [{"start": s, "end": e, "cur": cursors[idx]} for idx, (s, e) in enumerate(ranges)],
        }
        tmp = Path(str(seg_meta_path) + ".tmp")
        tmp.write_text(json.dumps(payload))
        tmp.replace(seg_meta_path)

    if already_done > 0 and on_progress:
        on_progress(already_done, total_size, 0.0)

    def fetch_range(idx: int, start: int, end: int):
        cur = cursors[idx]
        if cur > end:
            return
        for attempt in range(4):
            if cancel_event and cancel_event.is_set():
                with lock:
                    _save_meta(force=True)
                raise ApiError(499, "cancelled", "Download cancelled.")
            try:
                with direct_response(url, headers={"Range": f"bytes={cur}-{end}"}, allow_private=allow_private, timeout_s=45.0) as (resp, _):
                    if resp.status not in (200, 206):
                        raise ApiError(422, "download_failed", f"Range HTTP {resp.status}")
                    with part.open("r+b") as fh:
                        fh.seek(cur)
                        while cur <= end:
                            if cancel_event and cancel_event.is_set():
                                with lock:
                                    _save_meta(force=True)
                                raise ApiError(499, "cancelled", "Download cancelled.")
                            to_read = min(CHUNK_SIZE, end - cur + 1)
                            buf = resp.read(to_read)
                            if not buf:
                                break
                            fh.write(buf)
                            n = len(buf)
                            cur += n
                            with lock:
                                cursors[idx] = cur
                                done_total[0] += n
                                d = done_total[0]
                                _save_meta(force=False)
                            if on_progress:
                                spd = (d - already_done) / max(0.05, time.monotonic() - t0)
                                on_progress(d, total_size, spd)
                    if cur > end:
                        with lock:
                            _save_meta(force=True)
                        return
            except ApiError:
                with lock:
                    _save_meta(force=True)
                raise
            except Exception:
                with lock:
                    _save_meta(force=True)
                if attempt == 3:
                    raise
                time.sleep(0.5 * (2 ** attempt))
        if cur <= end:
            raise ApiError(422, "download_failed", "Segment transfer ended before completion.")

    with ThreadPoolExecutor(max_workers=len(ranges), thread_name_prefix="msd-seg") as pool:
        futs = [pool.submit(fetch_range, i, s, e) for i, (s, e) in enumerate(ranges)]
        for fut in futs:
            fut.result()
    seg_meta_path.unlink(missing_ok=True)
