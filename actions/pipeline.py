"""Download -> encode -> publish to a PRIVATE repo release. Public logs never see names or URLs."""
from __future__ import annotations

import base64
from collections import deque
from contextlib import redirect_stderr, redirect_stdout
import hashlib
from html.parser import HTMLParser
from io import StringIO
import json
import os
from pathlib import Path
import queue
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
from urllib.parse import parse_qs, unquote, urlencode, urlsplit
import uuid
import zipfile

JOB_ID = re.compile(r"[A-Za-z0-9_-]{1,64}")
REPO_RE = re.compile(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
ASSET_NAME_RE = re.compile(r"[A-Za-z0-9_.-]{1,128}")
MEDIA_DEMUXERS = "matroska,webm,mov,mp4,m4a,3gp,3g2,mj2,avi,mpegts,mpeg,flv,ogg,asf"
MEDIA_INPUT = ("-protocol_whitelist", "file,pipe", "-format_whitelist", MEDIA_DEMUXERS)
VIDEO_EXTS = {".mkv", ".mp4", ".webm", ".avi", ".mov", ".m4v", ".mpeg", ".mpg", ".ts", ".flv", ".wmv", ".ogv"}

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "backend"))
sys.path.insert(0, str(Path(__file__).resolve().parent))
import storage
from msd.media import direct_response, drive_link, looks_like_html

MODES = {
    "visually_lossless": ("20", "medium"),
    "balanced": ("25", "medium"),
    "compact": ("28", "medium"),
    "lossless": (None, "medium"),
}


class DeadlineReached(Exception):
    """Raised when the run's soft time budget is reached during a long step."""
PRESETS = {"ultrafast", "fast", "medium", "slow"}
AUDIO_MODES = {"copy", "aac", "opus"}
SUB_KEEP_MODES = {"all", "none"}
CONTAINERS = {"mkv", "mp4"}
SUB_MODELS = {"tiny", "base", "small", "medium", "large-v3"}
LIMIT = 2 * 1024**3  # GitHub release asset must be strictly smaller than 2 GiB.
MAX_TORRENT_BYTES = 5 * 1024 * 1024
MAX_CONTINUATIONS = 20
DEFAULT_SOFT_LIMIT_S = 5 * 3600  # target 5h per run; leaves ~1h margin for handover (configurable via MSD_SOFT_LIMIT_SECONDS)
PROGRESS_INTERVAL_S = 8.0

_GH_TOKEN: str | None = None
_ENCODER_CACHE: str | None = None
_ENCODER_LOCK = threading.Lock()


def _safe_media_env() -> dict[str, str]:
    """Minimal environment for media/download subprocesses with zero GitHub credentials."""
    path = os.environ.get("PATH") or os.defpath
    if "/usr/local/bin" not in path.split(os.pathsep):
        path = f"/usr/local/bin{os.pathsep}{path}"
    env = {"PATH": path, "LANG": "C.UTF-8"}
    for key in ("HOME", "TMPDIR", "TEMP", "TMP", "RUNNER_TEMP", "LD_LIBRARY_PATH", "XDG_CACHE_HOME"):
        val = os.environ.get(key)
        if val:
            env[key] = val
    return env


def _gh_env() -> dict[str, str]:
    """Environment for `gh` CLI calls only."""
    env = _safe_media_env()
    token = _GH_TOKEN or os.environ.get("GH_TOKEN") or ""
    if token:
        env["GH_TOKEN"] = token
    return env


def run(cmd, *, timeout=None, binary=False, stdin_bytes=None):
    env = _gh_env() if cmd[0] == "gh" else _safe_media_env()
    p = subprocess.run(
        cmd,
        input=stdin_bytes if binary else (stdin_bytes.decode("utf-8") if stdin_bytes else None),
        capture_output=True,
        text=not binary,
        env=env,
        stdin=None if stdin_bytes is not None else subprocess.DEVNULL,
        timeout=timeout,
    )
    if p.returncode:
        raise RuntimeError(f"{cmd[0]} failed (exit {p.returncode})")
    return p.stdout


# ---------------------------------------------------------------------------
# Pure-Python bencode decoder for .torrent inspection (no external dependency)
# ---------------------------------------------------------------------------

def _bdecode_at(buf: bytes, idx: int):
    if idx >= len(buf):
        raise ValueError("unexpected end of bencode")
    tag = buf[idx:idx + 1]
    if tag == b"i":
        end = buf.index(b"e", idx + 1)
        return int(buf[idx + 1:end]), end + 1
    if tag == b"l":
        idx += 1
        out = []
        while buf[idx:idx + 1] != b"e":
            val, idx = _bdecode_at(buf, idx)
            out.append(val)
        return out, idx + 1
    if tag == b"d":
        idx += 1
        out = {}
        while buf[idx:idx + 1] != b"e":
            key, idx = _bdecode_at(buf, idx)
            if not isinstance(key, bytes):
                raise ValueError("bencode dict key must be bytes")
            val, idx = _bdecode_at(buf, idx)
            out[key] = val
        return out, idx + 1
    if b"0" <= tag <= b"9":
        colon = buf.index(b":", idx)
        length = int(buf[idx:colon])
        if length < 0 or colon + 1 + length > len(buf):
            raise ValueError("invalid bencode byte length")
        start = colon + 1
        return buf[start:start + length], start + length
    raise ValueError("invalid bencode token")


def _safe_decode_utf8(raw: bytes | str) -> str:
    if isinstance(raw, str):
        return raw
    return raw.decode("utf-8", errors="replace")


def parse_torrent_bytes(data: bytes) -> dict:
    """Return torrent name and 1-based file list matching aria2c --select-file indices."""
    root, _ = _bdecode_at(data, 0)
    if not isinstance(root, dict) or b"info" not in root or not isinstance(root[b"info"], dict):
        raise ValueError("invalid torrent metadata")
    info = root[b"info"]
    name = _safe_decode_utf8(info.get(b"name.utf-8") or info.get(b"name") or b"torrent").strip() or "torrent"
    files = []
    if b"files" in info and isinstance(info[b"files"], list):
        for idx, entry in enumerate(info[b"files"], start=1):
            if not isinstance(entry, dict):
                continue
            parts = entry.get(b"path.utf-8") or entry.get(b"path") or []
            if not isinstance(parts, list) or not parts:
                continue
            rel = "/".join(_safe_decode_utf8(p).replace("\\", "/") for p in parts)
            size = int(entry.get(b"length") or 0)
            leaf = rel.rsplit("/", 1)[-1]
            ext = Path(leaf).suffix.lower()
            files.append({
                "index": idx,
                "name": leaf,
                "path": rel,
                "size": max(0, size),
                "is_video": ext in VIDEO_EXTS,
            })
    else:
        size = int(info.get(b"length") or 0)
        ext = Path(name).suffix.lower()
        files.append({
            "index": 1,
            "name": name,
            "path": name,
            "size": max(0, size),
            "is_video": ext in VIDEO_EXTS,
        })
    return {"name": name, "files": files}


def normalize_select_files(raw) -> list[int] | None:
    """Parse select_files from list[int] or string like '1,3-5' into sorted 1-based ints."""
    if raw is None or raw == "":
        return None
    indices: set[int] = set()
    if isinstance(raw, list):
        for item in raw:
            if type(item) is not int or item < 1 or item > 100_000:
                raise ValueError("invalid select_files entry")
            indices.add(item)
    elif isinstance(raw, str):
        for part in raw.split(","):
            token = part.strip()
            if not token:
                continue
            if "-" in token:
                a_s, _, b_s = token.partition("-")
                if not a_s.strip().isdigit() or not b_s.strip().isdigit():
                    raise ValueError("invalid select_files range")
                a, b = int(a_s.strip()), int(b_s.strip())
                if a < 1 or b < a or (b - a) > 10_000 or b > 100_000:
                    raise ValueError("invalid select_files range")
                indices.update(range(a, b + 1))
            elif token.isdigit():
                val = int(token)
                if val < 1 or val > 100_000:
                    raise ValueError("invalid select_files entry")
                indices.add(val)
            else:
                raise ValueError("invalid select_files token")
    else:
        raise ValueError("invalid select_files type")
    return sorted(indices) or None


def _validate_url_or_magnet(source: str) -> str:
    if not isinstance(source, str) or not source or len(source) > 16384 or any(ord(c) < 32 for c in source):
        raise ValueError("invalid source")
    url = urlsplit(source)
    if (url.scheme in ("http", "https") and url.hostname) or (url.scheme == "magnet" and url.query):
        return source
    raise ValueError("unsupported source scheme")


def normalize_source(entry, job_id: str | None = None) -> dict:
    """Normalize a source entry (str or dict) into a canonical validated dict."""
    if isinstance(entry, str):
        return {"url": _validate_url_or_magnet(entry)}
    if not isinstance(entry, dict):
        raise ValueError("invalid source object")
    out: dict = {}
    if "url" in entry and entry["url"] is not None:
        out["url"] = _validate_url_or_magnet(entry["url"])
    elif "torrent_path" in entry and entry["torrent_path"] is not None:
        tp = entry["torrent_path"]
        if not isinstance(tp, str) or not tp.startswith("jobs/") or ".." in tp.split("/") or not tp.endswith(".torrent") or len(tp) > 256:
            raise ValueError("invalid torrent_path")
        if not re.fullmatch(r"jobs/[A-Za-z0-9_-]{1,64}/[A-Za-z0-9_.-]{1,128}\.torrent", tp):
            raise ValueError("invalid torrent_path")
        if job_id is not None and not tp.startswith(f"jobs/{job_id}/"):
            raise ValueError("torrent_path must belong to this job")
        out["torrent_path"] = tp
    elif "torrent_release_tag" in entry and "torrent_asset" in entry:
        tag = entry["torrent_release_tag"]
        asset = entry["torrent_asset"]
        if not isinstance(tag, str) or not re.fullmatch(r"job-[A-Za-z0-9_-]{1,64}", tag):
            raise ValueError("invalid torrent_release_tag")
        if not isinstance(asset, str) or not ASSET_NAME_RE.fullmatch(asset) or not asset.endswith(".torrent"):
            raise ValueError("invalid torrent_asset")
        out["torrent_release_tag"] = tag
        out["torrent_asset"] = asset
    else:
        raise ValueError("source requires url or torrent reference")
    if "select_files" in entry and entry["select_files"] is not None:
        sel = normalize_select_files(entry["select_files"])
        if sel:
            out["select_files"] = sel
    if "name" in entry and isinstance(entry["name"], str) and entry["name"].strip():
        out["name"] = _sanitize_display_name(entry["name"])
    return out


def _sanitize_display_name(name: str) -> str:
    clean = os.path.basename(name.replace("\\", "/")).strip()
    clean = re.sub(r"[\x00-\x1f\x7f<>:\"|?*]+", "_", clean)
    return clean[:200] or "video"


def validate_job(job, *, job_id: str | None = None):
    if not isinstance(job, dict):
        raise ValueError("job must be an object")
    action = job.get("action", "process")
    if action not in ("process", "inspect"):
        raise ValueError("invalid action")
    sources = job.get("sources")
    if not isinstance(sources, list) or not 1 <= len(sources) <= 32:
        raise ValueError("job requires 1–32 sources")
    for source in sources:
        normalize_source(source, job_id=job_id)
    if job.get("mode", "visually_lossless") not in MODES:
        raise ValueError("invalid compression mode")
    if job.get("preset") is not None and job.get("preset") not in PRESETS:
        raise ValueError("invalid encoder preset")
    height = job.get("height")
    if height is not None and (type(height) is not int or not 144 <= height <= 2160 or height % 2):
        raise ValueError("invalid output height")
    if job.get("subtitles") not in (None, "srt", "embed"):
        raise ValueError("invalid subtitle mode")
    if job.get("subtitles_when", "all") not in ("all", "missing_only"):
        raise ValueError("invalid subtitles_when mode")
    if job.get("model") is not None and job.get("model") not in SUB_MODELS:
        raise ValueError("invalid subtitle model")
    lang = job.get("language")
    if lang is not None and (not isinstance(lang, str) or not re.fullmatch(r"[A-Za-z-]{2,12}", lang)):
        raise ValueError("invalid subtitle language")
    if job.get("audio_mode", "copy") not in AUDIO_MODES:
        raise ValueError("invalid audio_mode")
    if job.get("subtitle_keep", "all") not in SUB_KEEP_MODES:
        raise ValueError("invalid subtitle_keep")
    if job.get("container", "mkv") not in CONTAINERS:
        raise ValueError("invalid container")
    if job.get("package") not in (None, "zip"):
        raise ValueError("invalid packaging mode")
    if job.get("allow_gpu") is not None and type(job.get("allow_gpu")) is not bool:
        raise ValueError("invalid allow_gpu")
    if job.get("storage_mode") not in (None, "release", "download_only"):
        raise ValueError("invalid storage_mode")
    sl = job.get("split_limit_bytes")
    if sl is not None and (type(sl) is not int or not 1024 <= sl <= storage.ASSET_LIMIT):
        raise ValueError("invalid split_limit_bytes")
    soft = job.get("soft_limit_seconds")
    if soft is not None and (type(soft) is not int or not 1 <= soft <= 21600):
        raise ValueError("invalid soft_limit_seconds")
    return job


# ---------------------------------------------------------------------------
# Hardware encoder detection (CPU libx265 unless a real GPU actually works)
# ---------------------------------------------------------------------------

def detect_encoder(*, allow_gpu: bool = True, force_cpu: bool = False) -> str:
    global _ENCODER_CACHE
    if os.environ.get("MSD_SIM_COPY_VIDEO") == "1":
        return "copy"  # test-only: stream-copy video so large-workload simulations are I/O bound
    if force_cpu or not allow_gpu:
        return "libx265"
    with _ENCODER_LOCK:
        if _ENCODER_CACHE is not None:
            return _ENCODER_CACHE
        chosen = "libx265"
        try:
            env = _safe_media_env()
            smi = subprocess.run(["nvidia-smi"], capture_output=True, env=env, stdin=subprocess.DEVNULL, timeout=5)
            if smi.returncode == 0:
                probe = subprocess.run(
                    ["ffmpeg", "-nostdin", "-hide_banner", "-v", "error", "-f", "lavfi",
                     "-i", "color=black:s=64x64:d=0.1", "-c:v", "hevc_nvenc", "-f", "null", "-"],
                    capture_output=True, env=env, stdin=subprocess.DEVNULL, timeout=15,
                )
                if probe.returncode == 0:
                    chosen = "hevc_nvenc"
        except Exception:
            chosen = "libx265"
        _ENCODER_CACHE = chosen
        return chosen


def encode_cmd(
    src,
    dst,
    mode,
    height,
    src_height,
    video_index=0,
    subtitles=(),
    *,
    encoder="libx265",
    preset=None,
    audio_mode="copy",
    subtitle_keep="all",
    container="mkv",
):
    crf, default_preset = MODES[mode]
    eff_preset = preset or default_preset
    cmd = ["ffmpeg", "-nostdin", "-y", "-v", "error", *MEDIA_INPUT, "-i", str(src)]
    if container == "mp4":
        cmd += ["-map", f"0:v:{video_index}", "-map", "0:a?"]
        mapped_subs = 0
        if subtitle_keep == "all":
            for idx, codec in enumerate(subtitles):
                if (codec or "").lower() in ("srt", "subrip", "ass", "ssa", "webvtt", "mov_text", "tx3g"):
                    cmd += ["-map", f"0:s:{idx}"]
                    mapped_subs += 1
        cmd += ["-dn", "-c", "copy"]
        if mapped_subs:
            cmd += ["-c:s", "mov_text"]
        v_out_idx = 0
    else:
        cmd += ["-map", "0", "-map", "-0:d?", "-dn"]
        if subtitle_keep == "none":
            cmd += ["-map", "-0:s?"]
        cmd += ["-c", "copy"]
        if subtitle_keep == "all":
            for index, codec in enumerate(subtitles):
                if (codec or "").lower() in ("mov_text", "tx3g"):
                    cmd += [f"-c:s:{index}", "srt"]
        v_out_idx = video_index

    if audio_mode == "aac":
        cmd += ["-c:a", "aac", "-b:a", "192k"]
    elif audio_mode == "opus":
        cmd += ["-c:a", "libopus", "-b:a", "128k"]

    if encoder == "copy":
        pass
    elif encoder == "hevc_nvenc":
        nv_preset = {"ultrafast": "p1", "fast": "p3", "medium": "p5", "slow": "p6"}.get(eff_preset, "p5")
        cmd += [f"-c:v:{v_out_idx}", "hevc_nvenc", f"-preset:v:{v_out_idx}", nv_preset]
        if crf is None:
            cmd += [f"-tune:v:{v_out_idx}", "lossless"]
        else:
            cmd += [f"-rc:v:{v_out_idx}", "vbr", f"-cq:v:{v_out_idx}", crf, f"-b:v:{v_out_idx}", "0"]
    else:
        cmd += [f"-c:v:{v_out_idx}", "libx265", f"-preset:v:{v_out_idx}", eff_preset,
                f"-tag:v:{v_out_idx}", "hvc1"] if container == "mp4" else [
                f"-c:v:{v_out_idx}", "libx265", f"-preset:v:{v_out_idx}", eff_preset]
        if crf is None:
            cmd += [f"-x265-params:v:{v_out_idx}", "lossless=1"]
        else:
            cmd += [f"-crf:v:{v_out_idx}", crf]

    if encoder != "copy" and height and height < src_height:  # never upscale
        cmd += [f"-filter:v:{v_out_idx}", f"scale=-2:{height}"]
    if container == "mp4":
        cmd += ["-movflags", "+faststart"]
    return cmd + [str(dst)]


class Events:
    def __init__(self, job_id, publish, initial=None):
        self.job_id = job_id
        self.publish = publish
        self.items = list(initial or ())
        self.lock = threading.Lock()

    def __call__(self, file, stage, **extra):
        with self.lock:
            while len(self.items) >= 200:
                drop_idx = next(
                    (k for k, item in enumerate(self.items) if item.get("stage") not in ("done", "inspected", "failed")),
                    0,
                )
                self.items.pop(drop_idx)
            self.items.append({
                "job_id": self.job_id,
                "event_id": uuid.uuid4().hex,
                "ts": time.time(),
                "file": file,
                "stage": stage,
                **extra,
            })
            snapshot = list(self.items)
        try:
            self.publish(snapshot)
        except Exception:
            if file == "job":  # Never report success without persisting private terminal state.
                raise
            print("event publish failed")


# ---------------------------------------------------------------------------
# HTTP / Google Drive / Torrent downloading
# ---------------------------------------------------------------------------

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


def resolve_drive_confirm(html_bytes: bytes, current_url: str) -> str | None:
    text = html_bytes.decode("utf-8", errors="ignore")
    parser = _DriveFormParser()
    parser.feed(text)
    if parser.action and "confirm" in parser.fields:
        return parser.action + ("&" if "?" in parser.action else "?") + urlencode(parser.fields)
    m = re.search(r'href="([^"]*export=download[^"]*confirm=[^"&]+[^"]*)"', text)
    if m:
        return m.group(1).replace("&amp;", "&")
    m2 = re.search(r"confirm=([0-9A-Za-z_\-]+)", text)
    if m2:
        u = urlsplit(current_url)
        q = {k: v[0] for k, v in parse_qs(u.query).items()}
        q["confirm"] = m2.group(1)
        return f"{u.scheme}://{u.netloc}{u.path}?{urlencode(q)}"
    return None


def _filename_from_headers(headers, url: str) -> str | None:
    cd = headers.get("Content-Disposition") or headers.get("content-disposition") or ""
    m = re.search(r"filename\*=UTF-8''([^;\r\n]+)", cd, re.I)
    if m:
        return _sanitize_display_name(unquote(m.group(1)).strip().strip('"'))
    m2 = re.search(r'filename="?([^";\r\n]+)"?', cd, re.I)
    if m2:
        return _sanitize_display_name(m2.group(1).strip())
    path_name = unquote(Path(urlsplit(url).path).name)
    if path_name and path_name not in ("download", "uc", "open", "view"):
        return _sanitize_display_name(path_name)
    return None


def _extract_cookies(headers) -> str | None:
    raw = headers.getlist("Set-Cookie") if hasattr(headers, "getlist") else []
    if not raw:
        single = headers.get("Set-Cookie")
        if single:
            raw = [single]
    pairs = []
    for item in raw:
        pair = item.split(";", 1)[0].strip()
        if "=" in pair:
            pairs.append(pair)
    return "; ".join(pairs) if pairs else None


def download(url, dest: Path, progress=None, *, deadline: float | None = None) -> str | None:
    """Download HTTP(S) or Google Drive file (handling Drive virus-scan HTML). Returns display name or None."""
    resolved, is_drive = drive_link(url)
    part = dest.with_suffix(dest.suffix + ".part")
    allow_private = os.environ.get("MSD_ALLOW_PRIVATE") == "1"
    headers = {}
    for hop in range(3):
        with direct_response(resolved, headers=headers, allow_private=allow_private, timeout_s=60.0) as (r, final_url):
            if r.status != 200:
                raise RuntimeError(f"HTTP {r.status}")
            ct = r.headers.get("Content-Type") or ""
            cookie = _extract_cookies(r.headers)
            if cookie:
                headers["Cookie"] = f"{headers['Cookie']}; {cookie}" if "Cookie" in headers else cookie
            display_name = _filename_from_headers(r.headers, final_url)
            size = int(r.headers.get("Content-Length") or 0)
            stream = r.stream(1 << 20)
            first_chunk = next(stream, b"")
            if is_drive and looks_like_html(ct, first_chunk):
                html_buf = bytearray(first_chunk)
                for extra in stream:
                    html_buf.extend(extra)
                    if len(html_buf) > 512 * 1024:
                        break
                nxt = resolve_drive_confirm(bytes(html_buf), final_url)
                if not nxt or hop == 2:
                    raise RuntimeError("drive_confirm_required")
                resolved = nxt
                continue
            started = last = time.monotonic()
            received = 0
            with open(part, "wb") as f:
                if first_chunk:
                    received += f.write(first_chunk)
                for chunk in stream:
                    if deadline is not None and time.monotonic() >= deadline:
                        part.unlink(missing_ok=True)
                        raise DeadlineReached("soft deadline reached during download")
                    received += f.write(chunk)
                    now = time.monotonic()
                    if progress and (now - last >= PROGRESS_INTERVAL_S or (size and received == size)):
                        speed = received / max(0.001, now - started)
                        progress(
                            bytes=received,
                            total_bytes=size or None,
                            speed_bps=round(speed),
                            percent=round(100 * received / size, 1) if size else None,
                            eta_seconds=max(0, round((size - received) / speed)) if size and speed else None,
                        )
                        last = now
            if progress:
                speed = received / max(0.001, time.monotonic() - started)
                progress(
                    bytes=received,
                    total_bytes=size or received or None,
                    speed_bps=round(speed),
                    percent=100.0 if (not size or received >= size) else round(100 * received / size, 1),
                    eta_seconds=0,
                )
        if size and part.stat().st_size != size:
            part.unlink(missing_ok=True)
            raise RuntimeError("incomplete download")
        part.rename(dest)
        return display_name
    raise RuntimeError("download_failed")


_ARIA_PCT_RE = re.compile(r"\((\d{1,3})%\)")
_ARIA_DL_RE = re.compile(r"DL:([0-9.]+)([KMG]?i?)B", re.I)
_ARIA_ETA_RE = re.compile(r"ETA:([0-9hms]+)")
_ARIA_SIZE_RE = re.compile(r"([0-9.]+)([KMG]?i?)B/([0-9.]+)([KMG]?i?)B", re.I)


def _parse_unit_bytes(val_s: str, unit: str) -> int:
    val = float(val_s)
    u = unit.lower().rstrip("i")
    mult = {"": 1, "k": 1024, "m": 1024**2, "g": 1024**3}.get(u, 1)
    return int(val * mult)


def _parse_aria_eta(raw: str) -> int | None:
    total = 0
    matched = False
    for num, unit in re.findall(r"(\d+)([hms])", raw):
        matched = True
        total += int(num) * {"h": 3600, "m": 60, "s": 1}[unit]
    return total if matched else None


def _run_aria2_with_progress(cmd: list[str], progress=None, *, timeout=None, deadline: float | None = None):
    """Run aria2c capturing only numeric progress; never expose filenames, trackers, or peers."""
    env = _safe_media_env()
    last = 0.0
    with subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL,
                          env=env, text=True, errors="replace") as child:
        started = time.monotonic()
        for line in child.stdout:
            if deadline is not None and time.monotonic() >= deadline:
                child.kill()
                child.wait()
                raise DeadlineReached("soft deadline reached during torrent download")
            if timeout and (time.monotonic() - started) > timeout:
                child.kill()
                child.wait()
                raise RuntimeError("aria2c timed out")
            if not progress:
                continue
            now = time.monotonic()
            if now - last < PROGRESS_INTERVAL_S:
                continue
            m_pct = _ARIA_PCT_RE.search(line)
            m_dl = _ARIA_DL_RE.search(line)
            if not m_pct and not m_dl:
                continue
            payload = {}
            if m_pct:
                payload["percent"] = float(min(100, int(m_pct.group(1))))
            if m_dl:
                payload["speed_bps"] = _parse_unit_bytes(m_dl.group(1), m_dl.group(2))
            m_sz = _ARIA_SIZE_RE.search(line)
            if m_sz:
                payload["bytes"] = _parse_unit_bytes(m_sz.group(1), m_sz.group(2))
                payload["total_bytes"] = _parse_unit_bytes(m_sz.group(3), m_sz.group(4))
            m_eta = _ARIA_ETA_RE.search(line)
            if m_eta:
                eta = _parse_aria_eta(m_eta.group(1))
                if eta is not None:
                    payload["eta_seconds"] = eta
            if payload:
                progress(**payload)
                last = now
        if child.wait() != 0:
            raise RuntimeError("aria2c failed")


def _fetch_private_torrent_from_repo(repo: str, torrent_path: str, dest: Path):
    raw = run(["gh", "api", f"repos/{repo}/contents/{torrent_path}",
               "-H", "Accept: application/vnd.github.raw+json"], binary=True, timeout=60)
    if len(raw) > MAX_TORRENT_BYTES:
        raise ValueError("torrent file too large")
    dest.write_bytes(raw)


def _fetch_private_torrent_from_release(repo: str, tag: str, asset_name: str, dest: Path):
    out_dir = dest.parent
    run(["gh", "release", "download", tag, "-R", repo, "-p", asset_name, "-D", str(out_dir), "--clobber"], timeout=60)
    downloaded = out_dir / asset_name
    if not downloaded.is_file() or downloaded.stat().st_size > MAX_TORRENT_BYTES:
        raise ValueError("torrent asset missing or too large")
    downloaded.replace(dest)


def fetch(source, work: Path, i: int, progress=None, *, torrent_loader=None, deadline: float | None = None) -> list[tuple[Path, str | None]]:
    """Fetch a normalized or raw source. Returns list of (local_path, private_display_name)."""
    src_obj = normalize_source(source) if isinstance(source, str) else source
    select_files = src_obj.get("select_files")
    custom_name = src_obj.get("name")

    is_torrent_ref = "torrent_path" in src_obj or "torrent_release_tag" in src_obj
    url = src_obj.get("url", "")
    parsed = urlsplit(url) if url else None
    is_torrent = is_torrent_ref or (parsed is not None and (parsed.scheme == "magnet" or parsed.path.lower().endswith(".torrent")))

    if is_torrent:
        out = work / f"t{i}"
        out.mkdir(parents=True, exist_ok=True)
        target = url
        if is_torrent_ref:
            if torrent_loader is None:
                raise RuntimeError("torrent_loader unavailable")
            metadata = work / f"t{i}.torrent"
            torrent_loader(src_obj, metadata)
            target = str(metadata)
        elif parsed.scheme != "magnet":
            metadata = work / f"t{i}.torrent"
            download(url, metadata)
            target = str(metadata)
        cmd = [
            "aria2c", "--no-conf=true", "--seed-time=0", "--bt-stop-timeout=600",
            "--allow-overwrite=true", "--file-allocation=none",
            "--summary-interval=8", "--enable-dht=true", "--enable-peer-exchange=true",
            "--bt-max-peers=80", "-d", str(out),
        ]
        if select_files:
            cmd.append("--select-file=" + ",".join(str(x) for x in select_files))
        cmd += ["--", target]
        _run_aria2_with_progress(cmd, progress=progress, deadline=deadline)
        out_root = out.resolve()
        paths = sorted(
            p for p in out.rglob("*")
            if p.is_file() and not p.is_symlink()
            and p.resolve().is_relative_to(out_root)
            and p.suffix.lower() in VIDEO_EXTS
        )
        return [(p, _sanitize_display_name(p.name)) for p in paths]

    dest = work / f"video{i}.bin"
    detected_name = download(url, dest, progress, deadline=deadline)
    return [(dest, custom_name or detected_name)]


def inspect_torrent_source(src_obj: dict, work: Path, i: int, *, torrent_loader=None) -> tuple[dict, Path]:
    """Fetch only metadata for a magnet or .torrent source and return (parsed_info, torrent_file_path)."""
    meta_dir = work / f"meta{i}"
    meta_dir.mkdir(parents=True, exist_ok=True)
    metadata = work / f"meta-{i + 1}.torrent"
    if "torrent_path" in src_obj or "torrent_release_tag" in src_obj:
        if torrent_loader is None:
            raise RuntimeError("torrent_loader unavailable")
        torrent_loader(src_obj, metadata)
    else:
        url = src_obj["url"]
        parsed = urlsplit(url)
        if parsed.scheme == "magnet":
            run([
                "aria2c", "--no-conf=true", "--bt-metadata-only=true", "--bt-save-metadata=true",
                "--bt-stop-timeout=150", "--enable-dht=true", "--enable-peer-exchange=true",
                "-d", str(meta_dir), "--", url,
            ], timeout=240)
            saved = sorted(p for p in meta_dir.glob("*.torrent") if p.is_file() and not p.is_symlink())
            if not saved:
                raise RuntimeError("magnet_metadata_failed")
            saved[0].replace(metadata)
        else:
            download(url, metadata)
    data = metadata.read_bytes()
    if len(data) > MAX_TORRENT_BYTES:
        raise ValueError("torrent file too large")
    return parse_torrent_bytes(data), metadata


# ---------------------------------------------------------------------------
# Encoding & Pipeline orchestration
# ---------------------------------------------------------------------------

def encode_with_progress(cmd, duration, emit, *, deadline: float | None = None):
    cmd = [cmd[0], "-progress", "pipe:1", "-nostats", *cmd[1:]]
    env = _safe_media_env()
    started = last = time.monotonic()
    fields = {}
    with subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL,
                          env=env, text=True) as child:
        for line in child.stdout:
            if deadline is not None and time.monotonic() >= deadline:
                child.terminate()
                try:
                    child.wait(timeout=5)
                except Exception:
                    child.kill()
                    child.wait()
                raise DeadlineReached("soft deadline reached during encode")
            key, separator, value = line.strip().partition("=")
            if not separator:
                continue
            if key != "progress":
                fields[key] = value
                continue
            now = time.monotonic()
            if now - last >= PROGRESS_INTERVAL_S or value == "end":
                raw_time = fields.get("out_time_us", "")
                pos = max(0, int(raw_time) / 1_000_000) if raw_time.lstrip("-").isdigit() else 0
                rate = pos / max(0.001, now - started)
                raw_size = fields.get("total_size", "")
                emit(
                    percent=round(min(100, 100 * pos / duration), 1) if duration else (100.0 if value == "end" else None),
                    bytes=int(raw_size) if raw_size.isdigit() else None,
                    speed_multiplier=round(rate, 2),
                    eta_seconds=max(0, round((duration - pos) / rate)) if duration and rate else None,
                )
                last = now
            fields.clear()
        if child.wait() != 0:
            raise RuntimeError("ffmpeg encoding failed")


def _output_display_name(raw_name: str | None, fallback: str, container: str) -> str:
    if not raw_name:
        return fallback
    stem = Path(raw_name).stem or Path(fallback).stem
    return _sanitize_display_name(f"{stem}.{container}")


_STORE_LOCK = threading.Lock()


def _cas_state(store, fn):
    if store is None:
        return None
    with _STORE_LOCK:
        for attempt in range(6):
            try:
                st = store.read()
                updated = fn(st)
                if updated is None:
                    return st
                return store.write(updated, st.get("version"))
            except storage.CASConflict:
                time.sleep(min(2.0, 0.25 * (attempt + 1)))
                continue
    return None


def _safe_transition(store, task_id: str, new_status: str, runner_id: str):
    if store is None or not runner_id:
        return None
    with _STORE_LOCK:
        for attempt in range(5):
            try:
                return storage.transition(store, task_id, new_status, runner_id)
            except storage.CASConflict as e:
                if "illegal" in str(e) or "claimed by another" in str(e):
                    return None
                time.sleep(min(2.0, 0.25 * (attempt + 1)))
                continue
    return None


def _claim_task_locked(store, task_id: str, runner_id: str):
    with _STORE_LOCK:
        return storage.claim_task(store, task_id, runner_id)


def _log_df(work: Path, label: str):
    try:
        du = shutil.disk_usage(work)
        free_mb = du.free // (1024 * 1024)
        used_mb = du.used // (1024 * 1024)
        total_mb = du.total // (1024 * 1024)
        print(f"{label}: df free={free_mb}MiB used={used_mb}MiB total={total_mb}MiB", flush=True)
    except Exception:
        pass


def process(
    job,
    work: Path,
    emit,
    upload,
    *,
    completed: set[str] | None = None,
    completed_sources: set[str] | None = None,
    deadline: float | None = None,
    torrent_loader=None,
    asset_downloader=None,
    existing_assets: set[str] | None = None,
    state: dict | None = None,
    job_id: str | None = None,
    store=None,
    runner_id: str | None = None,
    split_limit: int | None = None,
    ledger: list | None = None,
):
    """One downloader thread feeds the encoder; the small queue bounds disk use.
    Completed outputs are deleted immediately after verified upload and never accumulate on disk.
    Supports resuming from `completed` file keys and pausing gracefully before `deadline`.
    """
    validate_job(job, job_id=job_id)
    work.mkdir(parents=True, exist_ok=True)
    done_files = set(completed or ())
    done_sources = set(completed_sources or ())
    uploaded_names = set(existing_assets or ())
    sources = [normalize_source(s, job_id=job_id) for s in job["sources"]]
    eff_split_limit = split_limit or job.get("split_limit_bytes") or storage.ASSET_LIMIT
    storage_mode = job.get("storage_mode") or "release"
    if state is not None:
        state.setdefault("timed_out", False)
        state.setdefault("completed_count", len(done_files))
        state.setdefault("skipped_files", [])
        state.setdefault("remaining_sources", 0)
        state.setdefault("uploaded_single_assets", [])

    def past_deadline() -> bool:
        return deadline is not None and time.monotonic() >= deadline

    # Handle magnet/.torrent metadata inspection action.
    if job.get("action") == "inspect":
        failed = []
        for i, src_obj in enumerate(sources):
            key = f"inspect{i + 1}"
            try:
                emit(key, "inspecting")
                parsed, meta_path = inspect_torrent_source(src_obj, work, i, torrent_loader=torrent_loader)
                if upload and storage_mode != "download_only":
                    upload(meta_path)
                meta_path.unlink(missing_ok=True)
                emit(
                    key,
                    "inspected",
                    torrent_name=parsed["name"],
                    torrent_asset=meta_path.name,
                    files=parsed["files"][:500],
                    file_count=len(parsed["files"]),
                )
            except Exception:
                failed.append(key)
                emit(key, "failed", error="inspect_failed")
        return failed

    ready: queue.Queue = queue.Queue(maxsize=1)
    failed: list[str] = []
    failed_lock = threading.Lock()
    stop_event = threading.Event()
    source_counts: dict[str, int] = {}
    source_finished: dict[str, int] = {}
    timed_out_flag = [False]
    cancelled_flag = [False]
    remaining_sources_flag = [0]

    def _on_sig(_signum, _frame):
        cancelled_flag[0] = True
        stop_event.set()

    if threading.current_thread() is threading.main_thread():
        for _sig in (signal.SIGTERM, signal.SIGINT):
            try:
                signal.signal(_sig, _on_sig)
            except Exception:
                pass

    def producer():
        try:
            for i, src_obj in enumerate(sources):
                skey = f"source{i + 1}"
                name = f"file{i + 1}"
                if stop_event.is_set() or past_deadline():
                    timed_out_flag[0] = True
                    remaining_sources_flag[0] = max(remaining_sources_flag[0], len(sources) - i)
                    break
                if skey in done_sources or (f"{name}-1" in done_files and not (
                    "torrent_path" in src_obj or "torrent_release_tag" in src_obj
                    or (src_obj.get("url", "").startswith("magnet:"))
                    or src_obj.get("url", "").lower().endswith(".torrent")
                )):
                    if state is not None:
                        state["skipped_files"].append(f"{name}-1")
                    continue
                try:
                    emit(name, "downloading", **({"display_name": src_obj["name"]} if src_obj.get("name") else {}))
                    items = fetch(
                        src_obj,
                        work,
                        i,
                        lambda **p: emit(name, "downloading", **p),
                        torrent_loader=torrent_loader,
                        deadline=deadline,
                    )
                    if not items:
                        raise ValueError("source has no supported video files")
                    source_counts[skey] = len(items)
                    source_finished[skey] = 0
                    for n, (path, disp) in enumerate(items):
                        fkey = f"{name}-{n + 1}"
                        if fkey in done_files:
                            source_finished[skey] += 1
                            path.unlink(missing_ok=True)
                            if state is not None:
                                state["skipped_files"].append(fkey)
                            continue
                        ready.put((fkey, skey, path, disp))
                    if source_finished[skey] >= source_counts[skey]:
                        done_sources.add(skey)
                except DeadlineReached:
                    timed_out_flag[0] = True
                    stop_event.set()
                    remaining_sources_flag[0] = max(remaining_sources_flag[0], len(sources) - i)
                    break
                except Exception:
                    with failed_lock:
                        failed.append(name)
                    emit(name, "failed", error="source_fetch_failed")
        except BaseException:
            cancelled_flag[0] = True
            stop_event.set()
        finally:
            ready.put(None)

    prod_thread = threading.Thread(target=producer, daemon=True)
    prod_thread.start()

    container = job.get("container", "mkv")
    mode = job.get("mode", "visually_lossless")
    preset = job.get("preset")
    audio_mode = job.get("audio_mode", "copy")
    subtitle_keep = job.get("subtitle_keep", "all")
    allow_gpu = job.get("allow_gpu", True)

    while (item := ready.get()) is not None:
        name, skey, src, disp = item
        if timed_out_flag[0] or past_deadline():
            timed_out_flag[0] = True
            stop_event.set()
            src.unlink(missing_ok=True)
            continue

        if cancelled_flag[0]:
            src.unlink(missing_ok=True)
            break
        if store is not None and runner_id:
            claimed_ok = False
            for _ca in range(3):
                try:
                    (_claim_task_locked(store, name, runner_id))
                    claimed_ok = True
                    break
                except storage.CASConflict as ce:
                    msg = str(ce)
                    if "already complete" in msg or "task claimed" in msg:
                        print(f"{name}: skip claim ({msg})", flush=True)
                        break
                    print(f"{name}: retry claim CAS ({msg})", flush=True)
                    time.sleep(1.0 * (_ca + 1))
            if not claimed_ok:
                src.unlink(missing_ok=True)
                continue

        out_files_to_clean: list[Path] = []
        try:
            src_size = src.stat().st_size
            # Disk guard: source + output estimate + one streaming split part (if needed) + 512 MiB reserve
            ok_disk, free_bytes = disk_guard(work, src_size, src_size, split_limit=eff_split_limit)
            if not ok_disk:
                _safe_transition(store, name, "failed", runner_id or "")
                with failed_lock:
                    failed.append(name)
                emit(name, "failed", error="insufficient_disk_space", free_bytes=free_bytes)
                print(f"{name}: disk_guard refused (free={free_bytes} src={src_size})", flush=True)
                continue

            emit(name, "probing", **({"display_name": disp} if disp else {}))
            probe = json.loads(run([
                "ffprobe", "-v", "error", *MEDIA_INPUT,
                "-show_streams", "-show_format", "-of", "json", str(src),
            ]))
            streams = probe["streams"]
            videos = [s for s in streams if s["codec_type"] == "video"]
            video_index, video = next(
                (i, s) for i, s in enumerate(videos)
                if not s.get("disposition", {}).get("attached_pic")
            )
            src_h = int(video["height"])
            subtitles = [s.get("codec_name") for s in streams if s["codec_type"] == "subtitle"]
            has_audio = any(s.get("codec_type") == "audio" for s in streams)
            out = work / f"{name}.{container}"
            out_files_to_clean.append(out)
            out_disp = _output_display_name(disp, out.name, container)
            raw_duration = probe.get("format", {}).get("duration")
            try:
                duration = float(raw_duration)
                if not 0 < duration < 1e9:
                    duration = None
            except (TypeError, ValueError):
                duration = None

            if storage_mode == "download_only":
                before = src_size
                done_files.add(name)
                _safe_transition(store, name, "done", runner_id or "")
                emit(
                    name,
                    "done",
                    display_name=disp or out_disp,
                    original_bytes=before,
                    final_bytes=before,
                    reduction_pct=0.0,
                    duration=duration,
                    mode=mode,
                    source_key=skey,
                    storage_mode="download_only",
                )
                if state is not None:
                    state["completed_count"] = len(done_files)
                continue

            encoder = detect_encoder(allow_gpu=allow_gpu)
            emit(name, "encoding", mode=mode, encoder=encoder, display_name=out_disp)
            try:
                cmd = encode_cmd(
                    src, out, mode, job.get("height"), src_h, video_index, subtitles,
                    encoder=encoder, preset=preset, audio_mode=audio_mode,
                    subtitle_keep=subtitle_keep, container=container,
                )
                encode_with_progress(cmd, duration, lambda **p: emit(name, "encoding", **p), deadline=deadline)
            except RuntimeError:
                if encoder == "hevc_nvenc":
                    encoder = "libx265"
                    out.unlink(missing_ok=True)
                    emit(name, "encoding", mode=mode, encoder=encoder, fallback="cpu", display_name=out_disp)
                    cmd = encode_cmd(
                        src, out, mode, job.get("height"), src_h, video_index, subtitles,
                        encoder=encoder, preset=preset, audio_mode=audio_mode,
                        subtitle_keep=subtitle_keep, container=container,
                    )
                    encode_with_progress(cmd, duration, lambda **p: emit(name, "encoding", **p), deadline=deadline)
                else:
                    raise

            files = [out]
            srt_asset_name = None
            sub_mode = job.get("subtitles")
            sub_when = job.get("subtitles_when", "all")
            should_gen_sub = bool(sub_mode) and has_audio and (sub_when == "all" or len(subtitles) == 0)
            if should_gen_sub:
                from msd.subtitles_ai import generate_srt_for_video
                srt = work / f"{name}.srt"
                out_files_to_clean.append(srt)
                emit(name, "subtitles", model=job.get("model", "small"))
                with redirect_stdout(StringIO()), redirect_stderr(StringIO()):
                    sub_info = generate_srt_for_video(
                        out,
                        srt_out_path=srt,
                        work_dir=work,
                        model_name=job.get("model", "small"),
                        language=job.get("language", "auto"),
                        on_progress=lambda p: emit(name, "subtitles", percent=p.get("pct")),
                    )
                if sub_mode == "embed" and container == "mkv":
                    muxed = work / f"{name}.sub.mkv"
                    out_files_to_clean.append(muxed)
                    iso3 = (sub_info or {}).get("iso3") or "und"
                    lang_name = (sub_info or {}).get("language_name") or "Generated"
                    new_sub_idx = 0 if subtitle_keep == "none" else len(subtitles)
                    run([
                        "ffmpeg", "-nostdin", "-y", "-v", "error",
                        "-i", str(out), "-i", str(srt),
                        "-map", "0", "-map", "1", "-c", "copy",
                        f"-metadata:s:s:{new_sub_idx}", f"language={iso3}",
                        f"-metadata:s:s:{new_sub_idx}", f"title=Generated ({lang_name})",
                        str(muxed),
                    ])
                    muxed.replace(out)
                    srt.unlink(missing_ok=True)
                else:
                    files.append(srt)
                    srt_asset_name = srt.name

            emit(name, "verifying")
            run([
                "ffmpeg", "-nostdin", "-v", "error", "-xerror", *MEDIA_INPUT,
                "-i", str(out), "-map", "0:v?", "-map", "0:a?", "-f", "null", "-",
            ])
            before, after = src.stat().st_size, out.stat().st_size
            # Source file is no longer needed; drop it before splitting/uploading to maximize free disk.
            src.unlink(missing_ok=True)
            ok_up, free_up = disk_guard(work, 0, after, split_limit=eff_split_limit)
            if not ok_up:
                raise RuntimeError(f"insufficient disk space for upload ({free_up} bytes free)")

            reduction = round(100 * (1 - after / before), 1) if before > 0 else 0.0
            emit(name, "uploading", final_bytes=after, display_name=out_disp)
            _safe_transition(store, name, "uploading", runner_id or "")

            upload_meta: dict | None = None
            for f in files:
                res = upload(f)
                if f == out and isinstance(res, dict):
                    upload_meta = res
                if isinstance(res, dict):
                    for an in res.get("assets", []):
                        uploaded_names.add(an)
                    if not res.get("split"):
                        if state is not None:
                            state["uploaded_single_assets"].append(f.name)
                else:
                    uploaded_names.add(f.name)
                    if state is not None:
                        state["uploaded_single_assets"].append(f.name)
                # Strict incremental cleanup: delete local output immediately after verified upload.
                f.unlink(missing_ok=True)

            _safe_transition(store, name, "uploaded", runner_id or "")
            _safe_transition(store, name, "verified", runner_id or "")
            _safe_transition(store, name, "done", runner_id or "")

            done_files.add(name)
            source_finished[skey] = source_finished.get(skey, 0) + 1
            if source_finished[skey] >= source_counts.get(skey, 1):
                done_sources.add(skey)

            if store is not None and ledger is not None:
                def _persist_progress(st):
                    st["progress"] = len(done_files)
                    st["ledger"] = list(ledger)
                    tasks = dict(st.get("tasks") or {})
                    tasks[name] = {
                        "status": "done",
                        "owner": runner_id or "",
                        "lease_expiry": time.time() + 300,
                    }
                    st["tasks"] = tasks
                    return st
                _cas_state(store, _persist_progress)

            extra = {
                "asset_name": out.name,
                "display_name": out_disp,
                "original_bytes": before,
                "final_bytes": after,
                "reduction_pct": reduction,
                "duration": duration,
                "encoder": encoder,
                "mode": mode,
                "source_key": skey,
            }
            if upload_meta:
                if upload_meta.get("sha256"):
                    extra["sha256"] = upload_meta["sha256"]
                if upload_meta.get("split"):
                    extra["split"] = True
                    extra["manifest_asset"] = upload_meta.get("manifest_asset")
                    extra["part_assets"] = upload_meta.get("part_assets", [])
            if srt_asset_name:
                extra["srt_asset"] = srt_asset_name
            emit(name, "done", **extra)
            if state is not None:
                state["completed_count"] = len(done_files)
        except DeadlineReached:
            timed_out_flag[0] = True
            stop_event.set()
            _safe_transition(store, name, "pending", runner_id or "")
            for f in out_files_to_clean:
                f.unlink(missing_ok=True)
        except Exception as exc:
            _safe_transition(store, name, "failed", runner_id or "")
            with failed_lock:
                failed.append(name)
            err_code = "insufficient_disk_space" if "insufficient" in str(exc).lower() else "processing_or_publish_failed"
            emit(name, "failed", error=err_code)
            for f in out_files_to_clean:
                f.unlink(missing_ok=True)
        finally:
            src.unlink(missing_ok=True)
            _log_df(work, name)

    prod_thread.join(timeout=30)
    if cancelled_flag[0]:
        if state is not None:
            state["cancelled"] = True
            state["completed_count"] = len(done_files)
        return failed
    if timed_out_flag[0]:
        if state is not None:
            state["timed_out"] = True
            state["remaining_sources"] = remaining_sources_flag[0]
            state["completed_count"] = len(done_files)
        return failed

    # Build optional ZIP archive by fetching verified single-file assets on demand (only when < 2 GiB).
    if storage_mode != "download_only" and job.get("package") == "zip" and "outputs.zip" not in uploaded_names:
        has_split = any(n.endswith(".manifest.json") for n in uploaded_names)
        if has_split:
            emit("package", "skipped", error="package_exceeds_release_limit")
        elif asset_downloader is not None and done_files:
            package_files: list[Path] = []
            try:
                for aname in sorted(uploaded_names):
                    if aname in ("outputs.zip",) or aname.endswith(".torrent") or aname.endswith(".manifest.json") or ".part" in aname:
                        continue
                    target = work / aname
                    try:
                        asset_downloader(aname, target)
                        if target.is_file():
                            package_files.append(target)
                    except Exception:
                        pass
                if package_files:
                    total_bytes = sum(f.stat().st_size for f in package_files)
                    ok_zip, _ = disk_guard(work, total_bytes, total_bytes, split_limit=eff_split_limit)
                    if total_bytes >= LIMIT or not ok_zip:
                        raise ValueError("package exceeds release limit or disk space")
                    archive = work / "outputs.zip"
                    emit("package", "packaging")
                    with zipfile.ZipFile(archive, "w", compression=zipfile.ZIP_STORED) as z:
                        for f in package_files:
                            z.write(f, f.name)
                    if archive.stat().st_size >= LIMIT:
                        raise ValueError("package exceeds release limit")
                    upload(archive)
                    emit("package", "done", asset_name="outputs.zip", final_bytes=archive.stat().st_size)
                    archive.unlink(missing_ok=True)
            except Exception:
                failed.append("package")
                emit("package", "failed", error="package_or_publish_failed")
            finally:
                for f in package_files:
                    f.unlink(missing_ok=True)
                (work / "outputs.zip").unlink(missing_ok=True)
                _log_df(work, "package")
    return failed


# ---------------------------------------------------------------------------
# GitHub release asset upload recovery & continuation
# ---------------------------------------------------------------------------

def retry(operation, *, attempts=3):
    for attempt in range(attempts):
        try:
            return operation()
        except (RuntimeError, subprocess.TimeoutExpired):
            if attempt == attempts - 1:
                raise
            time.sleep(2 ** attempt)


def _release_meta(repo: str, tag: str) -> dict:
    return json.loads(run(["gh", "api", f"repos/{repo}/releases/tags/{tag}"], timeout=60))


def _find_asset(meta: dict, name: str) -> dict | None:
    return next((a for a in meta.get("assets", []) if a.get("name") == name), None)


def _remote_sha256(repo: str, tag: str, entry: dict, scratch: Path) -> str:
    """Prefer GitHub's stored digest; otherwise download and hash (never trust size alone)."""
    d = entry.get("digest")
    if isinstance(d, str) and d.startswith("sha256:"):
        return d[7:]
    scratch.mkdir(parents=True, exist_ok=True)
    run(["gh", "release", "download", tag, "-R", repo, "-p", entry["name"], "-D", str(scratch), "--clobber"], timeout=1800)
    got = scratch / entry["name"]
    try:
        return storage.sha256_file(got)
    finally:
        got.unlink(missing_ok=True)


def upload_asset(
    repo: str,
    tag: str,
    asset: Path,
    ledger: list | None = None,
    scratch: Path | None = None,
    *,
    job_id: str = "",
    source_file_id: str = "",
):
    """Upload under a temporary name, verify (exists, uploaded, size, SHA-256), then rename to the final
    name. Never overwrites a final asset: if it exists with a matching hash it is skipped, a mismatch fails.
    Returns the verified asset entry. Local deletion by the caller is only allowed after this returns."""
    scratch = scratch or Path(tempfile.gettempdir()) / "msd-verify"
    local_sha = storage.sha256_file(asset)
    size = asset.stat().st_size
    final, tmp_name = asset.name, asset.name + ".uploading"

    def do_upload():
        meta = _release_meta(repo, tag)
        cur = _find_asset(meta, final)
        if cur and cur.get("state") == "uploaded":
            if storage.verify_upload(cur, asset, _remote_sha256(repo, tag, cur, scratch)):
                return cur  # already there and identical: skip, never overwrite
            raise RuntimeError("final asset exists with different content; refusing to overwrite")
        leftovers = [_find_asset(meta, tmp_name)] + ([cur] if cur else [])  # cur here is not "uploaded"
        for stale in leftovers:
            if stale and stale.get("id"):
                try:
                    run(["gh", "api", "--method", "DELETE", f"repos/{repo}/releases/assets/{stale['id']}"], timeout=30)
                except Exception:
                    pass
        tmp_path = asset.with_name(tmp_name)
        tmp_path.unlink(missing_ok=True)
        os.link(asset, tmp_path)
        try:
            run(["gh", "release", "upload", tag, str(tmp_path), "-R", repo], timeout=3000)
        finally:
            tmp_path.unlink(missing_ok=True)
        up = _find_asset(_release_meta(repo, tag), tmp_name)
        if not up or not storage.verify_upload(up, asset, _remote_sha256(repo, tag, up, scratch)):
            raise RuntimeError("private release asset failed verification")
        run(["gh", "api", "--method", "PATCH", f"repos/{repo}/releases/assets/{up['id']}", "-f", f"name={final}"], timeout=60)
        done = _find_asset(_release_meta(repo, tag), final)
        if not storage.verify_upload(done, asset, local_sha):
            raise RuntimeError("renamed asset failed verification")
        return done

    entry = retry(do_upload)
    if ledger is not None:
        fid = source_file_id or Path(final).stem
        tmp_state = {"ledger": ledger}
        storage.record_ledger_entry(tmp_state, job_id, fid, [final], size, local_sha, status="verified")
        ledger[:] = tmp_state["ledger"]
    return entry


def upload_output(
    repo: str,
    tag: str,
    f: Path,
    ledger: list | None = None,
    part_size: int | None = None,
    *,
    split_limit: int | None = None,
    job_id: str = "",
    source_file_id: str = "",
):
    """Upload one finished output; split into verified parts plus a manifest only above the asset limit."""
    orig_size = f.stat().st_size
    orig_sha = storage.sha256_file(f)
    eff_limit = split_limit or storage.ASSET_LIMIT
    fid = source_file_id or f.stem

    if not storage.needs_split(orig_size, limit=eff_limit, margin=0 if split_limit else storage.SAFETY_MARGIN):
        upload_asset(repo, tag, f, ledger, job_id=job_id, source_file_id=fid)
        return {"split": False, "asset_name": f.name, "assets": [f.name], "sha256": orig_sha, "size": orig_size}

    # Clean up orphan unmanifested `.partNNN` assets or stale incomplete split sets (e.g. a deleted part).
    try:
        meta = _release_meta(repo, tag)
        rel_assets = meta.get("assets", [])
        to_delete = list(storage.orphan_split_parts(rel_assets, f.name))
        man_entry = _find_asset(meta, f"{f.name}.manifest.json")
        if man_entry:
            # Check if existing split set is incomplete or belongs to a different output hash
            man_scratch = f.parent / ".man_check"
            man_scratch.mkdir(exist_ok=True)
            stale = False
            try:
                run(["gh", "release", "download", tag, "-R", repo, "-p", man_entry["name"], "-D", str(man_scratch), "--clobber"], timeout=120)
                man_doc = json.loads((man_scratch / man_entry["name"]).read_text())
                uploaded_set = {a.get("name") for a in rel_assets if a.get("state") == "uploaded"}
                parts_present = all(p.get("name") in uploaded_set for p in man_doc.get("parts", []))
                if (not parts_present) or (man_doc.get("original_sha256") != orig_sha):
                    stale = True
            except Exception:
                stale = True
            finally:
                shutil.rmtree(man_scratch, ignore_errors=True)
            if stale:
                to_delete.append(man_entry)
                to_delete.extend(a for a in rel_assets if str(a.get("name", "")).startswith(f"{f.name}.part"))
        seen_ids = set()
        for orphan in to_delete:
            oid = orphan.get("id")
            if oid and oid not in seen_ids:
                seen_ids.add(oid)
                run(["gh", "api", "--method", "DELETE", f"repos/{repo}/releases/assets/{oid}"], timeout=30)
    except Exception:
        pass

    eff_part_size = part_size or (
        max(1024, eff_limit - min(storage.SAFETY_MARGIN, eff_limit // 4))
        if split_limit else storage.DEFAULT_PART_SIZE
    )
    parts_dir = f.parent / (f.name + ".parts")
    parts_dir.mkdir(exist_ok=True)
    part_names: list[str] = []
    try:
        gen = storage.split_iter(f, parts_dir, eff_part_size)
        manifest = None
        while True:
            try:
                part, _entry = next(gen)
            except StopIteration as stop:
                manifest = stop.value
                break
            upload_asset(repo, tag, part, None, job_id=job_id, source_file_id=fid)
            part_names.append(part.name)
            part.unlink(missing_ok=True)  # only reached after verified upload
        mpath = parts_dir / (f.name + ".manifest.json")
        mpath.write_text(json.dumps(manifest, indent=1))
        upload_asset(repo, tag, mpath, None, job_id=job_id, source_file_id=fid)
        all_assets = part_names + [mpath.name]
        if ledger is not None:
            tmp_state = {"ledger": ledger}
            storage.record_ledger_entry(
                tmp_state, job_id, fid, all_assets, orig_size, orig_sha,
                status="verified", manifest_asset=mpath.name,
            )
            ledger[:] = tmp_state["ledger"]
        return {
            "split": True,
            "asset_name": f.name,
            "manifest_asset": mpath.name,
            "part_assets": part_names,
            "assets": all_assets,
            "sha256": orig_sha,
            "size": orig_size,
        }
    finally:
        shutil.rmtree(parts_dir, ignore_errors=True)


def disk_guard(work: Path, source_bytes: int, output_est: int, *, split_limit: int | None = None) -> tuple[bool, int]:
    free = shutil.disk_usage(work).free
    eff_limit = split_limit or storage.ASSET_LIMIT
    split = storage.needs_split(output_est, limit=eff_limit, margin=0 if split_limit else storage.SAFETY_MARGIN)
    # split_iter writes one part at a time, so a split copy never exceeds one part
    extra = min(output_est, storage.DEFAULT_PART_SIZE if not split_limit else eff_limit) if split else 0
    return free >= source_bytes + output_est + extra + 512 * 1024**2, free


def _extract_checkpoint(
    history: list[dict],
    release_assets: list[dict],
    state_ledger: list[dict] | None = None,
) -> tuple[set[str], set[str], set[str], int]:
    """Derive already-completed file keys and source keys verified against uploaded release assets."""
    uploaded_names = {
        a["name"] for a in release_assets
        if a.get("state") == "uploaded" and isinstance(a.get("name"), str)
    }
    latest_by_file: dict[str, dict] = {}
    continuations = 0
    for ev in history:
        if not isinstance(ev, dict):
            continue
        f = ev.get("file")
        if f == "job" and ev.get("stage") == "continuing":
            continuations += 1
        if isinstance(f, str):
            latest_by_file[f] = ev
    completed_files: set[str] = set()
    completed_sources: set[str] = set()
    for f, ev in latest_by_file.items():
        if f in ("job", "package") or ev.get("stage") != "done":
            continue
        srt_ok = (not ev.get("srt_asset")) or (ev["srt_asset"] in uploaded_names)
        if ev.get("manifest_asset"):
            parts_ok = all(p in uploaded_names for p in (ev.get("part_assets") or []))
            if ev["manifest_asset"] in uploaded_names and parts_ok and srt_ok:
                completed_files.add(f)
                sk = ev.get("source_key")
                if isinstance(sk, str):
                    completed_sources.add(sk)
            continue
        asset_name = ev.get("asset_name") or f"{f}.mkv"
        if asset_name in uploaded_names and srt_ok:
            completed_files.add(f)
            sk = ev.get("source_key")
            if isinstance(sk, str):
                completed_sources.add(sk)
    if state_ledger:
        verified, _ = storage.verify_ledger_against_release(state_ledger, release_assets)
        for entry in verified:
            fid = entry.get("source_file_id")
            if isinstance(fid, str) and re.fullmatch(r"file\d+-\d+", fid):
                completed_files.add(fid)
    return completed_files, completed_sources, uploaded_names, continuations


def _gh_cli(args, input_bytes=None):
    return run(["gh", *args], timeout=120, stdin_bytes=input_bytes)


def _open_store(repo: str, job_id: str):
    return storage.GhContentsStore(_gh_cli, repo, job_id)


def _init_state(store, job_id: str, runner_id: str, release_assets: list[dict], job: dict | None = None) -> dict:
    """Read the checkpoint (latest, else previous, else rebuild from the release ledger) and take the lease."""
    try:
        st = store.read()
    except FileNotFoundError:
        st = storage.rebuild_state_from_release(job_id, release_assets)
        st.pop("version", None)  # absent -> first write creates version 1
    now = time.time()
    env_gen = int(os.environ.get("MSD_HANDOVER_GEN") or 0)
    state_gen = int(st.get("handover_generation") or 0)
    if env_gen < state_gen:
        return {"_busy": True, "_superseded": True}
    if st.get("lease_owner") and st.get("lease_owner") != runner_id and not storage.lease_expired(st, now):
        return {"_busy": True}
    tasks = dict(st.get("tasks") or {})
    if job:
        for i, _s in enumerate(job.get("sources") or []):
            fkey = f"file{i + 1}-1"
            tasks.setdefault(fkey, {"status": "pending"})
        st["config_summary"] = {
            "mode": job.get("mode", "visually_lossless"),
            "preset": job.get("preset"),
            "height": job.get("height"),
            "container": job.get("container", "mkv"),
            "package": job.get("package"),
            "source_count": len(job.get("sources") or []),
        }
    st["tasks"] = tasks
    st.update(
        lease_owner=runner_id,
        lease_expiry=now + 300,
        last_heartbeat=now,
        run_id=os.environ.get("GITHUB_RUN_ID", ""),
        status="running",
    )
    return st


def _wait_for_new_run(
    proc_repo: str,
    job_id: str,
    handover_id: str,
    store,
    current_run_id: str = "",
    timeout_s: int = 300,
) -> bool:
    """Handover is confirmed only when Actions API shows a new run in_progress AND it holds the lease."""
    end = time.monotonic() + timeout_s
    delay = 8.0
    while time.monotonic() < end:
        time.sleep(delay)
        delay = min(delay * 1.5, 30)
        try:
            st = store.read()
        except Exception:
            continue
        if st.get("taken_over_handover") != handover_id or not st.get("lease_owner"):
            continue
        new_rid = str(st.get("run_id") or "")
        if proc_repo and new_rid and new_rid != str(current_run_id):
            try:
                run_obj = json.loads(run(["gh", "api", f"repos/{proc_repo}/actions/runs/{new_rid}"], timeout=30))
                if run_obj.get("status") in ("in_progress", "completed"):
                    return True
            except Exception:
                continue
        elif not proc_repo:
            return True
    return False


def main(job_id: str):
    global _GH_TOKEN
    if not JOB_ID.fullmatch(job_id):
        sys.exit("invalid job id")
    _GH_TOKEN = os.environ.pop("GH_TOKEN", None)
    if not _GH_TOKEN:
        sys.exit("missing private storage credential")
    repo = os.environ.get("STORE_REPO", "")
    if not REPO_RE.fullmatch(repo):
        sys.exit("invalid storage repository")
    tag = f"job-{job_id}"
    if run(["gh", "api", f"repos/{repo}", "--jq", ".private"], timeout=30).strip() != "true":
        sys.exit("storage repository is not private; refusing to publish")

    job = validate_job(
        json.loads(run([
            "gh", "api", f"repos/{repo}/contents/jobs/{job_id}.json",
            "-H", "Accept: application/vnd.github.raw+json",
        ], timeout=60)),
        job_id=job_id,
    )
    existing = subprocess.run(
        ["gh", "api", f"repos/{repo}/releases/tags/{tag}"],
        capture_output=True, text=True, env=_gh_env(), stdin=subprocess.DEVNULL, timeout=30,
    )
    history: list[dict] = []
    release_assets: list[dict] = []
    if existing.returncode != 0:
        run(["gh", "release", "create", tag, "-R", repo, "--title", f"Job {job_id}", "--notes", "[]"], timeout=60)
    else:
        rel_obj = json.loads(existing.stdout)
        release_assets = rel_obj.get("assets") or []
        try:
            parsed_body = json.loads(rel_obj.get("body") or "[]")
            if isinstance(parsed_body, list):
                history = parsed_body
        except ValueError:
            history = []
        if history and history[-1].get("file") == "job" and history[-1].get("stage") == "done":
            # Verify release assets still satisfy any recorded ledger before early-exiting.
            ledger_ok = True
            try:
                _chk_store = _open_store(repo, job_id)
                _chk_st = _chk_store.read()
                _chk_ledger = _chk_st.get("ledger") or []
                if _chk_ledger:
                    _, _miss = storage.verify_ledger_against_release(_chk_ledger, release_assets)
                    if _miss:
                        ledger_ok = False
                        print(f"missing {len(_miss)} ledger asset(s); resuming recovery", flush=True)
            except Exception:
                pass
            if ledger_ok:
                print("job already complete; nothing to do")
                return

    runner_id = uuid.uuid4().hex
    store = None
    sstate: dict = {}
    for _init_try in range(4):
        try:
            store = _open_store(repo, job_id)
            sstate = _init_state(store, job_id, runner_id, release_assets, job=job)
            if sstate.get("_busy"):
                print("superseded by newer handover generation; exiting" if sstate.get("_superseded") else "another run holds a live lease; exiting")
                return
            break
        except Exception:
            store = None
            sstate = {}
            time.sleep(min(4.0, 0.75 * (_init_try + 1)))

    completed_files, completed_sources, uploaded_names, continuations = _extract_checkpoint(
        history, release_assets, state_ledger=sstate.get("ledger") if isinstance(sstate, dict) else None
    )
    if store is not None and isinstance(sstate, dict):
        for _wtry in range(4):
            try:
                cur_state = sstate if _wtry == 0 else _init_state(store, job_id, runner_id, release_assets, job=job)
                if cur_state.get("_busy"):
                    print("superseded by newer handover generation; exiting" if cur_state.get("_superseded") else "another run holds a live lease; exiting")
                    return
                verified_ledger, missing_ledger = storage.verify_ledger_against_release(cur_state.get("ledger") or [], release_assets)
                cur_state["ledger"] = verified_ledger
                tasks = dict(cur_state.get("tasks") or {})
                for fk, tv in list(tasks.items()):
                    if tv.get("status") in ("done", "verified") and fk not in completed_files:
                        tasks[fk] = {"status": "pending"}
                for miss in missing_ledger:
                    fid = miss.get("source_file_id")
                    if fid and fid in tasks:
                        tasks[fid] = {"status": "pending"}
                cur_state["tasks"] = tasks
                if os.environ.get("MSD_HANDOVER_ID"):
                    cur_state["taken_over_handover"] = os.environ["MSD_HANDOVER_ID"]
                sstate = store.write(cur_state, cur_state.get("version"))
                break
            except Exception:
                if _wtry == 3:
                    store = None
                else:
                    time.sleep(min(4.0, 0.75 * (_wtry + 1)))
    safe_completed_sources: set[str] = set()
    for i, raw_src in enumerate(job["sources"]):
        s = normalize_source(raw_src, job_id=job_id)
        is_torrent = "torrent_path" in s or "torrent_release_tag" in s or s.get("url", "").startswith("magnet:") or s.get("url", "").lower().endswith(".torrent")
        if not is_torrent and f"file{i + 1}-1" in completed_files:
            safe_completed_sources.add(f"source{i + 1}")
        elif is_torrent and s.get("select_files"):
            expected = {f"file{i + 1}-{k}" for k in range(1, len(s["select_files"]) + 1)}
            if expected.issubset(completed_files):
                safe_completed_sources.add(f"source{i + 1}")

    def publish(ev):
        trimmed = list(ev)
        payload = json.dumps(trimmed, separators=(",", ":")).encode("utf-8")
        while len(payload) > 115_000 and len(trimmed) > 2:
            drop_idx = next(
                (k for k, item in enumerate(trimmed[:-1]) if item.get("stage") not in ("done", "inspected", "failed")),
                0,
            )
            trimmed.pop(drop_idx)
            payload = json.dumps(trimmed, separators=(",", ":")).encode("utf-8")

        def edit():
            return run(["gh", "release", "edit", tag, "-R", repo, "--notes-file", "-"], timeout=30, stdin_bytes=payload)

        return retry(edit) if ev[-1]["file"] == "job" else edit()

    hb_stop = threading.Event()

    def _hb():
        while not hb_stop.wait(60):
            try:
                if store:
                    with _STORE_LOCK:
                        st = store.read()
                        if st.get("lease_owner") == runner_id:
                            st["lease_expiry"] = time.time() + 300
                            st["last_heartbeat"] = time.time()
                            store.write(st, st.get("version"))
            except Exception:
                pass  # lost CAS: re-read next tick

    hb_thread = threading.Thread(target=_hb, daemon=True)
    hb_thread.start()
    emit = Events(job_id, publish, initial=history[-180:] if history else None)
    soft_limit = int(job.get("soft_limit_seconds") or os.environ.get("MSD_SOFT_LIMIT_SECONDS") or DEFAULT_SOFT_LIMIT_S)
    split_limit = job.get("split_limit_bytes") or (int(os.environ["MSD_SPLIT_LIMIT_BYTES"]) if os.environ.get("MSD_SPLIT_LIMIT_BYTES") else None)
    deadline = time.monotonic() + soft_limit if soft_limit > 0 else None
    run_state: dict = {}
    ledger: list = list(sstate.get("ledger") or []) if isinstance(sstate, dict) else []

    def torrent_loader(src_obj: dict, dest: Path):
        if "torrent_path" in src_obj:
            _fetch_private_torrent_from_repo(repo, src_obj["torrent_path"], dest)
        elif "torrent_release_tag" in src_obj:
            _fetch_private_torrent_from_release(repo, src_obj["torrent_release_tag"], src_obj["torrent_asset"], dest)

    def asset_downloader(aname: str, dest: Path):
        run(["gh", "release", "download", tag, "-R", repo, "-p", aname, "-D", str(dest.parent), "--clobber"], timeout=1800)

    title = job.get("title")
    gen_num = int((sstate.get("handover_generation") if isinstance(sstate, dict) else 0) or os.environ.get("MSD_HANDOVER_GEN") or continuations or 0)
    emit(
        "job",
        "running",
        resumed=bool(completed_files),
        resumed_files=len(completed_files),
        continuation=gen_num,
        **({"title": str(title)[:200]} if isinstance(title, str) and title.strip() else {}),
    )
    with tempfile.TemporaryDirectory(prefix="msd-", dir=os.environ.get("RUNNER_TEMP")) as temp:
        failed = process(
            job,
            Path(temp),
            emit,
            lambda f: upload_output(repo, tag, f, ledger, split_limit=split_limit, job_id=job_id),
            completed=completed_files,
            completed_sources=safe_completed_sources,
            deadline=deadline,
            torrent_loader=torrent_loader,
            asset_downloader=asset_downloader,
            existing_assets=uploaded_names,
            state=run_state,
            job_id=job_id,
            store=store,
            runner_id=runner_id,
            split_limit=split_limit,
            ledger=ledger,
        )

    hb_stop.set()
    hb_thread.join(timeout=5)

    if run_state.get("timed_out"):
        proc_repo = os.environ.get("PROCESS_REPO") or os.environ.get("GITHUB_REPOSITORY", "")
        proc_ref = os.environ.get("PROCESS_REF", "main")
        current_run_id = os.environ.get("GITHUB_RUN_ID", "")
        handed = False
        try:
            # Step 4: verify completed outputs actually exist in the release before handover.
            live_assets = _release_meta(repo, tag).get("assets", [])
            verified_ledger, missing_ledger = storage.verify_ledger_against_release(ledger, live_assets)
            if store is not None:
                def _save_pre_handover(st):
                    st["ledger"] = verified_ledger
                    st["progress"] = run_state.get("completed_count", 0)
                    tasks = dict(st.get("tasks") or {})
                    for miss in missing_ledger:
                        fid = miss.get("source_file_id")
                        if fid and fid in tasks:
                            tasks[fid] = {"status": "pending"}
                    st["tasks"] = tasks
                    return st
                _cas_state(store, _save_pre_handover)

            hid = uuid.uuid4().hex
            for attempt in range(4):  # exponential backoff, bounded; checkpoint is never advanced past on failure
                try:
                    st = storage.prepare_handover(store, runner_id, hid)
                    if st.get("status") == "needs_attention":
                        emit("job", "needs_attention", reason=st.get("reason", "handover refused"))
                        return
                    run([
                        "gh", "workflow", "run", "msd-process.yml", "-R", proc_repo, "--ref", proc_ref,
                        "-f", f"job_id={job_id}",
                        "-f", f"generation={st['handover_generation']}",
                        "-f", f"handover_id={hid}",
                    ], timeout=60)
                    emit(
                        "job",
                        "continuing",
                        continuation=st["handover_generation"],
                        completed_count=run_state.get("completed_count", 0),
                        remaining_sources=run_state.get("remaining_sources", 0),
                    )
                    if _wait_for_new_run(proc_repo, job_id, hid, store, current_run_id=current_run_id):
                        handed = True
                        break
                except storage.CASConflict:
                    pass
                time.sleep(storage.backoff(attempt))
        except Exception:
            pass
        if handed:
            print("handover confirmed; next run holds the lease")
            return
        if store is not None:
            _cas_state(
                store,
                lambda st: st if st.get("status") == "done" else {**st, "status": "needs_attention", "reason": "handover_failed", "lease_owner": None, "lease_expiry": 0},
            )
        emit("job", "needs_attention", reason="handover_failed", completed_count=run_state.get("completed_count", 0))
        print("handover failed; checkpoint kept, sweeper/user attention required")
        sys.exit(1)

    term_status = "cancelled" if run_state.get("cancelled") else ("failed" if failed else "done")
    if store is not None:
        def _finish_state(st):
            st["ledger"] = list(ledger)
            tasks = dict(st.get("tasks") or {})
            for entry in ledger:
                fid = entry.get("source_file_id")
                if fid and entry.get("status") == "verified" and tasks.get(fid, {}).get("status") != "done":
                    tasks[fid] = {**tasks.get(fid, {}), "status": "done"}
            st["tasks"] = tasks
            st["progress"] = run_state.get("completed_count", 0)
            st["status"] = term_status
            st["lease_owner"] = None
            st["lease_expiry"] = 0
            return st
        _cas_state(store, _finish_state)
    emit("job", term_status, failed_count=len(failed))
    print(f"finished; {len(failed)} failed")
    sys.exit(1 if (failed or run_state.get("cancelled")) else 0)


if __name__ == "__main__":
    try:
        main(sys.argv[1])
    except Exception:
        sys.exit("job failed (details withheld from public log)")
