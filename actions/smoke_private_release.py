"""Real GitHub release round trip for synthetic CI media; never run on user jobs."""
import base64
import functools
import hashlib
import http.server
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import threading
import zipfile


def gh(*args, input=None):
    return subprocess.run(["gh", *args], input=input, capture_output=True, check=True).stdout


def main():
    repo = os.environ["GITHUB_REPOSITORY"]
    prefix = "motionssalt/motionsalt-download-runner"
    if repo.lower() != prefix or gh("api", f"repos/{repo}", "--jq", ".private").strip() != b"true":
        raise RuntimeError("smoke requires the private storage repository")
    run_id = os.environ["GITHUB_RUN_ID"]
    run_attempt = os.environ["GITHUB_RUN_ATTEMPT"]
    if not re.fullmatch(r"[0-9]+", run_id) or not re.fullmatch(r"[0-9]+", run_attempt):
        raise RuntimeError("invalid CI run ID")
    job_id = f"ci-smoke-{run_id}-{run_attempt}"
    location = f"repos/{repo}/contents/jobs/{job_id}.json"
    tag = f"job-{job_id}"
    staged_sha = None
    try:
        with tempfile.TemporaryDirectory(prefix="msd-ci-") as tmp:
            work = Path(tmp)
            fixture = work / "fixture.mp4"
            subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=320x240:rate=12:duration=2",
                            "-f", "lavfi", "-i", "sine=frequency=440:duration=2", "-c:v", "libx264", "-c:a", "aac", str(fixture)], check=True)
            handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=tmp)
            with http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler) as server:
                thread = threading.Thread(target=server.serve_forever, daemon=True)
                thread.start()
                try:
                    manifest = json.dumps({"sources": [f"http://127.0.0.1:{server.server_port}/fixture.mp4"],
                                           "height": 144, "mode": "balanced", "package": "zip"}).encode()
                    staged = gh("api", "--method", "PUT", location, "-f", "message=Stage synthetic Actions smoke fixture",
                                "-f", "content=" + base64.b64encode(manifest).decode())
                    staged_sha = json.loads(staged)["content"]["sha"]
                    env = dict(os.environ, STORE_REPO=repo, MSD_ALLOW_PRIVATE="1")
                    subprocess.run([sys.executable, str(Path(__file__).with_name("pipeline.py")), job_id], env=env, check=True)
                    # Replay an already-completed job to prove the no-op path against real GitHub release state.
                    replay = subprocess.check_output([sys.executable, str(Path(__file__).with_name("pipeline.py")), job_id], env=env)
                    if b"job already complete" not in replay:
                        raise RuntimeError("completed job replay was not idempotent")
                finally:
                    server.shutdown()
                    thread.join()
            release = json.loads(gh("api", f"repos/{repo}/releases/tags/{tag}"))
            events = json.loads(release["body"])
            if events[-1]["file"] != "job" or events[-1]["stage"] != "done":
                raise RuntimeError("missing private completion event")
            assets = {a["name"]: a for a in release["assets"] if a["state"] == "uploaded"}
            if set(assets) != {"file1-1.mkv", "outputs.zip"}:
                raise RuntimeError("unexpected private assets")
            for name, asset in assets.items():
                gh("release", "download", tag, "-R", repo, "-p", name, "-D", tmp)
                data = (work / name).read_bytes()
                if asset["size"] != len(data) or asset.get("digest") != "sha256:" + hashlib.sha256(data).hexdigest():
                    raise RuntimeError("private release asset failed integrity verification")
            with zipfile.ZipFile(work / "outputs.zip") as archive:
                if archive.namelist() != ["file1-1.mkv"] or archive.read("file1-1.mkv") != (work / "file1-1.mkv").read_bytes():
                    raise RuntimeError("ZIP output did not match the MKV")
            streams = json.loads(subprocess.check_output(["ffprobe", "-v", "error", "-show_streams", "-of", "json", str(work / "file1-1.mkv")]))["streams"]
            if not any(s["codec_type"] == "video" and s["codec_name"] == "hevc" and s["height"] == 144 for s in streams) or not any(s["codec_type"] == "audio" for s in streams):
                raise RuntimeError("unexpected processed streams")
    finally:
        try:
            if staged_sha:
                # The unique job ID belongs exclusively to this CI run. Clean up its release and tag only.
                released = subprocess.run(["gh", "release", "view", tag, "-R", repo], capture_output=True)
                if released.returncode == 0:
                    gh("release", "delete", tag, "-R", repo, "--cleanup-tag", "--yes")
        finally:
            if staged_sha:
                gh("api", "--method", "DELETE", location, "-f", "message=Remove synthetic Actions smoke fixture", "-f", "sha=" + staged_sha)
    print("Synthetic GitHub Actions smoke verified private timeline, HEVC+audio, ZIP, authenticated download, replay and cleanup.")


if __name__ == "__main__":
    main()
