"""Download -> encode -> publish to a PRIVATE repo release. Public logs never see names or URLs."""
import json, os, queue, re, subprocess, sys, tempfile, threading, time, uuid, zipfile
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

def run(cmd):
    # Media tools must not inherit the private storage credential or runner secrets.
    env = None if cmd[0] == "gh" else {"PATH": os.defpath, "LANG": "C.UTF-8"}
    p = subprocess.run(cmd, capture_output=True, text=True, env=env, stdin=subprocess.DEVNULL)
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

def encode_cmd(src, dst, mode, height, src_height):
    crf, preset = MODES[mode]
    cmd = ["ffmpeg", "-nostdin", "-y", "-v", "error", *MEDIA_INPUT, "-i", str(src), "-map", "0", "-c", "copy",
           "-c:v:0", "libx265", "-preset:v:0", preset]
    cmd += ["-x265-params", "lossless=1"] if crf is None else ["-crf", crf]
    if height and height < src_height:  # never upscale
        cmd += ["-vf", f"scale=-2:{height}"]
    return cmd + [str(dst)]

class Events:
    def __init__(self, job_id, publish):
        self.job_id, self.publish, self.items, self.lock = job_id, publish, [], threading.Lock()
    def __call__(self, file, stage, **extra):
        with self.lock:
            self.items.append({"job_id": self.job_id, "event_id": uuid.uuid4().hex, "ts": time.time(),
                               "file": file, "stage": stage, **extra})
            try:
                self.publish(self.items[-200:])
            except Exception:
                print("event publish failed")

def download(url, dest):
    url, _ = drive_link(url)
    part = dest.with_suffix(".part")
    with direct_response(url, allow_private=os.environ.get("MSD_ALLOW_PRIVATE") == "1") as (r, _):
        if r.status != 200:
            raise RuntimeError(f"HTTP {r.status}")
        size = int(r.headers.get("Content-Length") or 0)
        with open(part, "wb") as f:
            for chunk in r.stream(1 << 20):
                f.write(chunk)
    if size and part.stat().st_size != size:
        raise RuntimeError("incomplete download")
    part.rename(dest)

def fetch(source, work, i):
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
    download(source, dest)
    return [dest]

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
                paths = fetch(source, work, i)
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
            src_h = next(s["height"] for s in streams if s["codec_type"] == "video")
            out = work / f"{name}.mkv"
            emit(name, "encoding", mode=mode)
            run(encode_cmd(src, out, mode, job.get("height"), src_h))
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
            for f in files:
                if f.stat().st_size >= LIMIT:
                    raise RuntimeError("output exceeds 2 GiB release limit")
                upload(f)
                if job.get("package") == "zip":
                    package_files.append(f)
                else:
                    f.unlink()
            emit(name, "done", original_bytes=before, final_bytes=after,
                 reduction_pct=round(100 * (1 - after / before), 1), duration=probe.get("format", {}).get("duration"))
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
    if subprocess.run(["gh", "release", "view", tag, "-R", repo], capture_output=True).returncode:
        run(["gh", "release", "create", tag, "-R", repo, "--title", f"Job {job_id}", "--notes", "[]"])
    emit = Events(job_id, lambda ev: run(["gh", "release", "edit", tag, "-R", repo, "--notes", json.dumps(ev)]))
    with tempfile.TemporaryDirectory(prefix="msd-", dir=os.environ.get("RUNNER_TEMP")) as temp:
        failed = process(job, Path(temp), emit, lambda f: run(["gh", "release", "upload", tag, str(f), "-R", repo, "--clobber"]))
    emit("job", "failed" if failed else "done", failed_count=len(failed))
    print(f"finished; {len(failed)} failed")
    sys.exit(1 if failed else 0)

if __name__ == "__main__":
    try:
        main(sys.argv[1])
    except Exception:
        sys.exit("job failed (details withheld from public log)")
