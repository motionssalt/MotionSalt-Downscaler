"""Quick self-test: generates a multi-audio + subtitle MKV via ffmpeg and verifies ffprobe."""
import json
import shutil
import subprocess
import tempfile
import threading
import time
from pathlib import Path


class SelfTestManager:
    def __init__(self, ctx):
        self.ctx = ctx
        self.lock = threading.RLock()
        self.state = "idle"
        self.result = None
        self.thread = None

    def status(self):
        with self.lock:
            return {"state": self.state, "result": self.result}

    def start(self):
        with self.lock:
            if self.state == "running":
                return self.status()
            self.state = "running"
            self.result = None
            self.thread = threading.Thread(target=self._run, daemon=True, name="msd-selftest")
            self.thread.start()
            return self.status()

    def _run(self):
        t0 = time.monotonic()
        checks = {}
        try:
            with tempfile.TemporaryDirectory(prefix="msd-selftest-") as td:
                p = Path(td)
                srt = p / "sub.srt"
                srt.write_text("1\n00:00:00,000 --> 00:00:01,000\nHello test\n", encoding="utf-8")
                mkv = p / "sample.mkv"
                cmd = [
                    "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "color=c=black:s=320x240:d=1",
                    "-f", "lavfi", "-i", "sine=frequency=440:duration=1",
                    "-f", "lavfi", "-i", "sine=frequency=880:duration=1",
                    "-i", str(srt),
                    "-map", "0:v:0", "-map", "1:a:0", "-map", "2:a:0", "-map", "3:s:0",
                    "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac", "-c:s", "srt",
                    str(mkv),
                ]
                subprocess.run(cmd, check=True, capture_output=True, timeout=30)
                probe = subprocess.run(
                    ["ffprobe", "-v", "quiet", "-print_format", "json", "-show_streams", str(mkv)],
                    check=True,
                    capture_output=True,
                    text=True,
                    timeout=15,
                )
                streams = json.loads(probe.stdout).get("streams", [])
                checks["ffmpeg_mux"] = len(streams) == 4
                checks["audio_streams"] = sum(1 for s in streams if s.get("codec_type") == "audio")
                checks["subtitle_streams"] = sum(1 for s in streams if s.get("codec_type") == "subtitle")
            for mod in ("libtorrent", "faster_whisper"):
                try:
                    __import__(mod)
                    checks[mod] = True
                except ImportError:
                    checks[mod] = False
            ok = bool(checks.get("ffmpeg_mux") and checks.get("audio_streams") == 2 and checks.get("subtitle_streams") == 1)
            with self.lock:
                self.result = {"ok": ok, "took_s": round(time.monotonic() - t0, 2), "checks": checks}
                self.state = "done" if ok else "failed"
        except Exception as exc:
            with self.lock:
                self.result = {"ok": False, "took_s": round(time.monotonic() - t0, 2), "error": str(exc), "checks": checks}
                self.state = "failed"
