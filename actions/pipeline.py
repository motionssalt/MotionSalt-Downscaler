"""Download -> encode -> publish to a PRIVATE repo release. Public logs never see names or URLs."""
import hashlib, json, os, queue, re, subprocess, sys, tempfile, threading, time, uuid, zipfile
from collections import deque
from pathlib import Path
from urllib.parse import urlsplit
from contextlib import redirect_stderr, redirect_stdout
from io import StringIO

JOB_ID = re.compile(r"[A-Za-z0-9_-]{1,64}")
MEDIA_DEMUXERS = "matroska,webm,mov,mp4,m4a,3gp,3g2,mj2,avi,mpegts,mpeg,flv,ogg,asf"
MEDIA_INPUT = ("-protocol_whitelist", "file,pipe", "-format_whitelist", MEDIA_DEMUXERS)
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "backend"))
from msd.media import direct_response, drive_link

MODES = {"visually_lossless": ("20", "slow"), "balanced": ("25", "medium"), "lossless": (None, "medium")}
LIMIT = 2 * 1024**3  # GitHub release asset must be smaller than this

def run(cmd, *, timeout=None):
    # Media tools must not inherit the private storage credential or runner secrets.
    env = None if cmd[0] == "gh" else {"PATH": os.defpath, "LANG": "C.UTF-8"}
    p = subprocess.run(cmd, capture_output=True, text=True, env=env, stdin=subprocess.DEVNULL, timeout=timeout)
    if p.returncode:
        raise RuntimeError(f"{cmd[0]} failed (exit {p.returncode})")
    return p.stdout


def validate_job(job):
    if not isinstance(job, dict):
        raise ValueError("job must be an object")
    sources = job.get("sources")
    if not isinstance(sources, list) or not 1 <= len(sources) <= 32:
        raise ValueError("job requires 1–32 sources")
    for source in sources:
        if not isinstance(source, str) or not source or len(source) > 16384 or any(ord(c) < 32 for c in source):
            raise ValueError("invalid source")
        url = urlsplit(source)
        if not ((url.scheme in ("http", "https") and url.hostname) or (url.scheme == "magnet" and url.query)):
            raise ValueError("unsupported source scheme")
    if job.get("mode", "visually_lossless") not in MODES:
        raise ValueError("invalid compression mode")
    height = job.get("height")
    if height is not None and (type(height) is not int or not 144 <= height <= 2160 or height % 2):
        raise ValueError("invalid output height")
    if job.get("subtitles") not in (None, "srt", "embed"):
        raise ValueError("invalid subtitle mode")
    if job.get("package") not in (None, "zip"):
        raise ValueError("invalid packaging mode")
    return job

def encode_cmd(src, dst, mode, height, src_height, video_index=0, subtitles=()):
    crf, preset = MODES[mode]
    cmd = ["ffmpeg", "-nostdin", "-y", "-v", "error", *MEDIA_INPUT, "-i", str(src), "-map", "0", "-c", "copy",
           f"-c:v:{video_index}", "libx265", f"-preset:v:{video_index}", preset]
    cmd += [f"-x265-params:v:{video_index}", "lossless=1"] if crf is None else [f"-crf:v:{video_index}", crf]
    if height and height < src_height:  # never upscale
        cmd += [f"-filter:v:{video_index}", f"scale=-2:{height}"]
    for index, codec in enumerate(subtitles):
        if codec == "mov_text":  # MP4 text subtitles cannot be copied into Matroska.
            cmd += [f"-c:s:{index}", "srt"]
    return cmd + [str(dst)]

class Events:
    def __init__(self, job_id, publish):
        self.job_id, self.publish, self.items, self.lock = job_id, publish, deque(maxlen=200), threading.Lock()
    def __call__(self, file, stage, **extra):
        with self.lock:
            self.items.append({"job_id": self.job_id, "event_id": uuid.uuid4().hex, "ts": time.time(),
                               "file": file, "stage": stage, **extra})
            try:
                self.publish(list(self.items))
            except Exception:
                if file == "job":  # Never report success without the private terminal state.
                    raise
                print("event publish failed")

def download(url, dest, progress=None):
    url, _ = drive_link(url)
    part = dest.with_suffix(".part")
    with direct_response(url, allow_private=os.environ.get("MSD_ALLOW_PRIVATE") == "1") as (r, _):
        if r.status != 200:
            raise RuntimeError(f"HTTP {r.status}")
        size = int(r.headers.get("Content-Length") or 0)
        started = last = time.monotonic()
        received = 0
        with open(part, "wb") as f:
            for chunk in r.stream(1 << 20):
                received += f.write(chunk)
                now = time.monotonic()
                if progress and (now - last >= 10 or received == size):
                    speed = received / max(0.001, now - started)
                    progress(bytes=received, total_bytes=size or None, speed_bps=round(speed),
                             percent=round(100 * received / size, 1) if size else None,
                             eta_seconds=max(0, round((size - received) / speed)) if size and speed else None)
                    last = now
    if size and part.stat().st_size != size:
        raise RuntimeError("incomplete download")
    part.rename(dest)

def fetch(source, work, i, progress=None):
    parsed = urlsplit(source)
    if parsed.scheme == "magnet" or parsed.path.lower().endswith(".torrent"):
        out = work / f"t{i}"
        if parsed.scheme != "magnet":
            metadata = work / f"t{i}.torrent"
            download(source, metadata)
            source = str(metadata)
        run(["aria2c", "--no-conf=true", "--seed-time=0", "--bt-stop-timeout=600", "-d", str(out), "--", source])
        return sorted(p for p in out.rglob("*") if p.is_file() and not p.is_symlink()
                      and p.resolve().is_relative_to(out.resolve())
                      and p.suffix.lower() in (".mkv", ".mp4", ".webm", ".avi", ".mov"))
    dest = work / f"video{i}.bin"
    download(source, dest, progress)
    return [dest]


def encode_with_progress(cmd, duration, emit):
    cmd = [cmd[0], "-progress", "pipe:1", "-nostats", *cmd[1:]]
    env = {"PATH": os.defpath, "LANG": "C.UTF-8"}
    started = last = time.monotonic()
    fields = {}
    with subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL,
                          env=env, text=True) as child:
        for line in child.stdout:
            key, separator, value = line.strip().partition("=")
            if not separator:
                continue
            if key != "progress":
                fields[key] = value
                continue
            now = time.monotonic()
            if now - last >= 10 or value == "end":
                raw_time = fields.get("out_time_us", "")
                pos = max(0, int(raw_time) / 1_000_000) if raw_time.lstrip("-").isdigit() else 0
                rate = pos / max(0.001, now - started)
                raw_size = fields.get("total_size", "")
                emit(percent=round(min(100, 100 * pos / duration), 1) if duration else None,
                     bytes=int(raw_size) if raw_size.isdigit() else None,
                     speed_multiplier=round(rate, 2),
                     eta_seconds=max(0, round((duration - pos) / rate)) if duration and rate else None)
                last = now
            fields.clear()
        if child.wait() != 0:
            raise RuntimeError("ffmpeg encoding failed")

def process(job, work, emit, upload):
    """One downloader thread feeds the encoder; the small queue bounds disk use."""
    validate_job(job)
    work.mkdir(parents=True, exist_ok=True)
    ready, failed = queue.Queue(maxsize=1), []
    def producer():
        for i, source in enumerate(job["sources"]):
            name = f"file{i + 1}"
            try:
                emit(name, "downloading")
                paths = fetch(source, work, i, lambda **p: emit(name, "downloading", **p))
                if not paths:
                    raise ValueError("source has no supported video files")
                for n, path in enumerate(paths):
                    ready.put((f"{name}-{n + 1}", path))
            except Exception:
                failed.append(name); emit(name, "failed", error="source_fetch_failed")
        ready.put(None)
    threading.Thread(target=producer, daemon=True).start()
    package_files = []
    while (item := ready.get()) is not None:
        name, src = item
        try:
            mode = job.get("mode", "visually_lossless")
            probe = json.loads(run(["ffprobe", "-v", "error", *MEDIA_INPUT, "-show_streams", "-show_format", "-of", "json", str(src)]))
            streams = probe["streams"]
            videos = [s for s in streams if s["codec_type"] == "video"]
            video_index, video = next((i, s) for i, s in enumerate(videos)
                                      if not s.get("disposition", {}).get("attached_pic"))
            src_h = video["height"]
            subtitles = [s.get("codec_name") for s in streams if s["codec_type"] == "subtitle"]
            out = work / f"{name}.mkv"
            emit(name, "encoding", mode=mode)
            raw_duration = probe.get("format", {}).get("duration")
            try:
                duration = float(raw_duration)
                if not 0 < duration < 1e9:
                    duration = None
            except (TypeError, ValueError):
                duration = None
            encode_with_progress(encode_cmd(src, out, mode, job.get("height"), src_h, video_index, subtitles), duration,
                                 lambda **p: emit(name, "encoding", **p))
            files = [out]
            if job.get("subtitles"):
                from msd.subtitles_ai import generate_srt_for_video
                srt = work / f"{name}.srt"
                emit(name, "subtitles")
                with redirect_stdout(StringIO()), redirect_stderr(StringIO()):
                    generate_srt_for_video(out, srt_out_path=srt, work_dir=work, model_name=job.get("model", "small"))
                if job["subtitles"] == "embed":
                    muxed = work / f"{name}.sub.mkv"
                    run(["ffmpeg", "-y", "-v", "error", "-i", str(out), "-i", str(srt), "-map", "0", "-map", "1", "-c", "copy", str(muxed)])
                    muxed.replace(out)
                else:
                    files.append(srt)
            run(["ffmpeg", "-nostdin", "-v", "error", "-xerror", *MEDIA_INPUT, "-i", str(out),
                 "-map", "0:v?", "-map", "0:a?", "-f", "null", "-"])
            before, after = src.stat().st_size, out.stat().st_size
            emit(name, "uploading", final_bytes=after)
            for f in files:
                if f.stat().st_size >= LIMIT:
                    raise RuntimeError("output exceeds 2 GiB release limit")
                upload(f)
                if job.get("package") == "zip":
                    package_files.append(f)
                else:
                    f.unlink()
            emit(name, "done", original_bytes=before, final_bytes=after,
                 reduction_pct=round(100 * (1 - after / before), 1), duration=duration)
        except Exception:
            failed.append(name); emit(name, "failed", error="processing_or_publish_failed")
        finally:
            src.unlink(missing_ok=True)
    if package_files:
        try:
            archive = work / "outputs.zip"
            # Encoded media is already compressed. Reject before building a known-oversize archive.
            if sum(f.stat().st_size for f in package_files) >= LIMIT:
                raise ValueError("package exceeds release limit")
            with zipfile.ZipFile(archive, "w") as z:
                for f in package_files:
                    z.write(f, f.name)
            if archive.stat().st_size >= LIMIT:
                raise ValueError("package exceeds release limit")
            upload(archive)
            emit("package", "done", final_bytes=archive.stat().st_size)
        except Exception:
            failed.append("package"); emit("package", "failed", error="package_or_publish_failed")
    return failed

def retry(operation, *, attempts=3):
    for attempt in range(attempts):
        try:
            return operation()
        except (RuntimeError, subprocess.TimeoutExpired):
            if attempt == attempts - 1:
                raise
            time.sleep(2 ** attempt)


def upload_asset(repo, tag, asset):
    """Recover a lost upload response without deleting a verified copy of the same bytes."""
    with asset.open("rb") as source:
        digest = "sha256:" + hashlib.file_digest(source, "sha256").hexdigest()
    size = asset.stat().st_size

    def matches():
        meta = json.loads(run(["gh", "api", f"repos/{repo}/releases/tags/{tag}"], timeout=60))
        return any(entry.get("name") == asset.name and entry.get("state") == "uploaded" and
                   entry.get("size") == size and entry.get("digest") == digest
                   for entry in meta.get("assets", []))

    def upload():
        if not matches():
            run(["gh", "release", "upload", tag, str(asset), "-R", repo, "--clobber"], timeout=1800)
        if not matches():
            raise RuntimeError("private release asset failed verification")

    retry(upload)


def main(job_id):
    if not JOB_ID.fullmatch(job_id):
        sys.exit("invalid job id")
    if not os.environ.get("GH_TOKEN"):
        sys.exit("missing private storage credential")
    repo = os.environ["STORE_REPO"]
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repo):
        sys.exit("invalid storage repository")
    tag = f"job-{job_id}"
    if run(["gh", "api", f"repos/{repo}", "--jq", ".private"]).strip() != "true":
        sys.exit("storage repository is not private; refusing to publish")
    job = validate_job(json.loads(run(["gh", "api", f"repos/{repo}/contents/jobs/{job_id}.json",
                                       "-H", "Accept: application/vnd.github.raw+json"])))
    existing = subprocess.run(["gh", "release", "view", tag, "-R", repo, "--json", "body"],
                              capture_output=True, text=True)
    if existing.returncode:
        run(["gh", "release", "create", tag, "-R", repo, "--title", f"Job {job_id}", "--notes", "[]"])
    else:
        history = json.loads(json.loads(existing.stdout)["body"])
        if history and history[-1].get("file") == "job" and history[-1].get("stage") == "done":
            print("job already complete; nothing to do")
            return
    def publish(ev):
        # Retry the terminal marker; telemetry remains best-effort and time-limited.
        def edit():
            return run(["gh", "release", "edit", tag, "-R", repo, "--notes", json.dumps(ev)], timeout=30)
        return retry(edit) if ev[-1]["file"] == "job" else edit()

    emit = Events(job_id, publish)
    with tempfile.TemporaryDirectory(prefix="msd-", dir=os.environ.get("RUNNER_TEMP")) as temp:
        failed = process(job, Path(temp), emit, lambda f: upload_asset(repo, tag, f))
    emit("job", "failed" if failed else "done", failed_count=len(failed))
    print(f"finished; {len(failed)} failed")
    sys.exit(1 if failed else 0)

if __name__ == "__main__":
    try:
        main(sys.argv[1])
    except Exception:
        sys.exit("job failed (details withheld from public log)")
