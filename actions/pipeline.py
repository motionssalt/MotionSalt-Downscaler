"""Download -> encode -> publish to a PRIVATE repo release. Public logs never see names or URLs."""
import json, os, queue, subprocess, sys, threading, time, uuid, hashlib
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "backend"))
from msd.media import direct_response, drive_link, inspect_video

MODES = {"visually_lossless": ("20", "slow"), "balanced": ("25", "medium"), "lossless": (None, "medium")}
LIMIT = 2 * 1024**3  # GitHub release asset must be smaller than this

def run(cmd):
    p = subprocess.run(cmd, capture_output=True, text=True)
    if p.returncode:
        raise RuntimeError(p.stderr[-800:])
    return p.stdout

def encode_cmd(src, dst, mode, height, src_height):
    crf, preset = MODES[mode]
    cmd = ["ffmpeg", "-y", "-v", "error", "-i", str(src), "-map", "0", "-c", "copy",
           "-c:v", "libx265", "-preset", preset]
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
    if source.startswith("magnet:") or source.endswith(".torrent"):
        out = work / f"t{i}"
        run(["aria2c", "--seed-time=0", "--bt-stop-timeout=600", "-d", str(out), source])
        return [p for p in out.rglob("*") if p.suffix.lower() in (".mkv", ".mp4", ".webm", ".avi", ".mov")]
    dest = work / f"video{i}.bin"
    download(source, dest)
    return [dest]

def process(job, work, emit, upload):
    """One downloader thread feeds the encoder; the small queue bounds disk use."""
    work.mkdir(parents=True, exist_ok=True)
    ready, failed = queue.Queue(maxsize=1), []
    def producer():
        for i, source in enumerate(job["sources"]):
            name = f"file{i + 1}"
            try:
                emit(name, "downloading")
                for n, path in enumerate(fetch(source, work, i)):
                    ready.put((f"{name}-{n + 1}", path))
            except Exception as e:
                failed.append(name); emit(name, "failed", error=str(e)[:300])
        ready.put(None)
    threading.Thread(target=producer, daemon=True).start()
    while (item := ready.get()) is not None:
        name, src = item
        try:
            mode = job.get("mode", "visually_lossless")
            info = inspect_video(src)
            streams = json.loads(run(["ffprobe", "-v", "error", "-show_streams", "-of", "json", str(src)]))["streams"]
            src_h = next(s["height"] for s in streams if s["codec_type"] == "video")
            out = work / f"{name}.mkv"
            emit(name, "encoding", mode=mode)
            run(encode_cmd(src, out, mode, job.get("height"), src_h))
            files = [out]
            if job.get("subtitles"):
                from msd.subtitles_ai import generate_srt_for_video
                srt = work / f"{name}.srt"
                emit(name, "subtitles")
                generate_srt_for_video(out, srt_out_path=srt, work_dir=work, model_name=job.get("model", "small"))
                if job["subtitles"] == "embed":
                    muxed = work / f"{name}.sub.mkv"
                    run(["ffmpeg", "-y", "-v", "error", "-i", str(out), "-i", str(srt), "-map", "0", "-map", "1", "-c", "copy", str(muxed)])
                    muxed.replace(out)
                else:
                    files.append(srt)
            run(["ffmpeg", "-v", "error", "-xerror", "-i", str(out), "-f", "null", "-"])  # full decode check
            before, after = src.stat().st_size, out.stat().st_size
            for f in files:
                if f.stat().st_size >= LIMIT:
                    raise RuntimeError("output exceeds 2 GiB release limit")
                upload(f)
            emit(name, "done", original_bytes=before, final_bytes=after,
                 reduction_pct=round(100 * (1 - after / before), 1), duration=info.get("duration"))
            for f in files + [src]:
                f.unlink(missing_ok=True)
        except Exception as e:
            failed.append(name); emit(name, "failed", error=str(e)[:300])
    return failed

def main(job_id):
    repo, work = os.environ["STORE_REPO"], Path(os.environ.get("RUNNER_TEMP", "/tmp")) / "msd"
    tag = f"job-{job_id}"
    job = json.loads(run(["gh", "api", f"repos/{repo}/contents/jobs/{job_id}.json",
                          "-H", "Accept: application/vnd.github.raw+json"]))
    if run(["gh", "api", f"repos/{repo}", "--jq", ".private"]).strip() != "true":
        sys.exit("storage repository is not private; refusing to publish")
    if subprocess.run(["gh", "release", "view", tag, "-R", repo], capture_output=True).returncode:
        run(["gh", "release", "create", tag, "-R", repo, "--title", f"Job {job_id}", "--notes", "[]"])
    emit = Events(job_id, lambda ev: run(["gh", "release", "edit", tag, "-R", repo, "--notes", json.dumps(ev)]))
    failed = process(job, work, emit, lambda f: run(["gh", "release", "upload", tag, str(f), "-R", repo, "--clobber"]))
    print(f"finished; {len(failed)} failed")
    sys.exit(1 if failed else 0)

if __name__ == "__main__":
    try:
        main(sys.argv[1])
    except Exception:
        sys.exit("job failed (details withheld from public log)")
