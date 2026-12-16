"""Ordered, retryable Colab toolchain setup, isolated from the API loop."""
import copy
import os
import shutil
import subprocess
import sys
import threading
import time
from collections import deque
from pathlib import Path

from . import deps as depstate
from . import hardware, priority
from .errors import ApiError, busy

STEPS = {
    "python": "Detect Python",
    "gpu_check": "Detect hardware and GPU",
    "ffmpeg": "Verify FFmpeg and NVENC",
    "dependencies": "Install missing packages",
    "verify": "Verify toolchain",
    "download_engine": "Initialize download engine",
    "processing_engine": "Initialize processing engine",
}


def row(key, title):
    return dict(
        id=key,
        title=title,
        state="pending",
        percent=0,
        message="",
        bytes=None,
        total_bytes=None,
        speed_bps=None,
        started_at=None,
        took_s=None,
        sub=[],
        error=None,
    )


class SetupManager:
    def __init__(self, ctx, runner=None):
        self.ctx = ctx
        self.lock = threading.RLock()
        self.closed = threading.Event()
        self.thread = None
        self.current = None
        self.proc = None
        self.state = "idle"
        self.started_at = self.finished_at = None
        self.steps = [row(k, v) for k, v in STEPS.items()]
        self.runner = runner or LocalSetup(self)
        self.excerpt = deque(maxlen=16)
        self.capabilities = {
            "gpu": False,
            "gpu_name": None,
            "nvenc": False,
            "ffmpeg_version": None,
            "ffprobe_version": None,
            "libtorrent_version": None,
            "faster_whisper_version": None,
            "gpu_mem_total_mb": None,
            "gpu_mem_free_mb": None,
            "nvenc_reason": None,
            "cuda": False,
            "gpu_hint": None,
        }
        self.deps = getattr(ctx, "deps", None) or depstate.DependencyManager()

    def status(self):
        with self.lock:
            dependencies = self.deps.snapshot()
            return dict(
                state=self.state,
                ready=self.state == "done" and dependencies["state"] == depstate.INSTALLED,
                dependencies=dependencies,
                percent=round(sum(s["percent"] for s in self.steps) / len(self.steps), 1),
                current_step=self.current["id"] if self.current else None,
                started_at=self.started_at,
                finished_at=self.finished_at,
                steps=copy.deepcopy(self.steps),
                capabilities=dict(self.capabilities),
            )

    def start(self, retry=False, step=None, install_optional=True):
        with self.lock:
            if self.state == "running":
                raise busy("Setup is already running")
            if self.closed.is_set():
                raise busy("Session is closing")
            if step is not None and step not in STEPS:
                raise ApiError(422, "invalid_step", "Unknown setup step")
            if self.state == "done" and not retry and self.deps.state() == depstate.INSTALLED:
                return self.status()
            failed = next((i for i, s in enumerate(self.steps) if s["state"] == "failed"), 0)
            index = list(STEPS).index(step) if step else failed
            first_incomplete = next(
                (i for i, s in enumerate(self.steps) if s["state"] not in ("done", "skipped")),
                index,
            )
            index = min(index, first_incomplete)
            for i in range(index, len(self.steps)):
                key = self.steps[i]["id"]
                self.steps[i] = row(key, STEPS[key])
            self.state, self.started_at, self.finished_at = "running", time.time(), None
            self.thread = threading.Thread(
                target=self._run,
                args=(index, install_optional),
                daemon=True,
                name="msd-setup",
            )
            self.thread.start()
            return self.status()

    def log(self, message, source="setup", level="info"):
        with self.lock:
            e = self.ctx.bus.emit(
                level,
                source,
                self.current["id"] if self.current else "setup",
                str(message)[-2500:],
            )
            self.excerpt.append(e["message"])
            return e["message"]

    def progress(self, message, percent=None, **fields):
        with self.lock:
            clean = self.log(message)
            if self.current:
                if percent is not None:
                    self.current["percent"] = percent
                self.current.update(message=clean, **fields)
                self.ctx.bus.emit(
                    "debug",
                    "setup",
                    self.current["id"],
                    clean,
                    kind="progress",
                    progress={
                        "stage_id": self.current["id"],
                        "pct": self.current["percent"],
                        "current": fields.get("bytes"),
                        "total": fields.get("total_bytes"),
                        "rate": fields.get("speed_bps"),
                    },
                )

    def command(self, cmd, check=True, timeout=600, env=None):
        """Run a setup command at low priority with thread caps and stream output to the event bus."""
        cmd = priority.low_priority(cmd)
        run_env = priority.child_env(env)
        proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            errors="replace",
            env=run_env,
        )
        with self.lock:
            self.proc = proc
        tail = deque(maxlen=40)
        try:
            assert proc.stdout is not None
            for line in proc.stdout:
                txt = line.rstrip()
                if txt:
                    tail.append(txt)
                    self.log(txt, source="setup", level="debug")
            rc = proc.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            proc.kill()
            proc.wait()
            raise RuntimeError(f"Command timed out after {timeout}s: {' '.join(cmd[:3])}")
        finally:
            with self.lock:
                if self.proc is proc:
                    self.proc = None
        if check and rc != 0:
            errors = [ln for ln in tail if ln.startswith("ERROR")]
            snippet = " | ".join((errors or list(tail))[-6:]) or f"exit code {rc}"
            raise RuntimeError(f"{cmd[0]} failed ({rc}): {snippet}")
        return rc == 0

    def _run(self, index, install_optional=True):
        self.ctx.activity.begin("setup", "starting setup", pid_fn=lambda: self.proc.pid if self.proc else None)
        self.ctx.alog.info("Starting environment setup", scope="setup")
        try:
            for step in self.steps[index:]:
                with self.lock:
                    self.current = step
                    self.excerpt.clear()
                    step.update(state="running", started_at=time.time())
                self.ctx.activity.update("setup", stage=step["id"])
                self.progress(step["title"], 0)
                if self.closed.is_set():
                    raise RuntimeError("Session closed")
                skip = self.runner(step["id"], install_optional=install_optional)
                with self.lock:
                    took = round(time.time() - step["started_at"], 2)
                    msg = self.log(skip or f"{step['title']} complete in {took:g}s", level="success")
                    step.update(
                        state="skipped" if skip else "done",
                        message=msg,
                        percent=100,
                        took_s=took,
                    )
            self.ctx.alog.success("Environment setup completed", scope="setup")
        except Exception as exc:
            with self.lock:
                message = self.log(str(exc), level="error")
                self.current.update(
                    state="failed",
                    message=message,
                    error={"message": message, "log_excerpt": list(self.excerpt)},
                    took_s=round(time.time() - self.current["started_at"], 2),
                )
                outcome = "failed"
            self.ctx.alog.error(f"Setup failed: {exc}", scope="setup", exc=exc)
        else:
            outcome = "done"
        finally:
            with self.lock:
                self.current, self.finished_at = None, time.time()
                self.ctx.activity.end("setup")
                self.state = locals().get("outcome", "failed")

    def close(self):
        self.closed.set()
        with self.lock:
            p = self.proc
        if p and p.poll() is None:
            try:
                p.terminate()
            except OSError:
                pass


class LocalSetup:
    def __init__(self, manager):
        self.m = manager
        self.gpu = False
        self.nvenc = False
        self.cache = Path(self.m.ctx.content_dir) / ".cache" / "pip"

    def __call__(self, step_id, install_optional=True):
        return getattr(self, step_id)(install_optional=install_optional)

    def python(self, install_optional=True):
        info = hardware.python_info()
        self.m.log(f"Python {info['version']} at {info['path']}")

    def gpu_check(self, install_optional=True):
        found = hardware.gpus()
        info = found[0] if found else {}
        self.gpu = bool(found)
        with self.m.lock:
            self.m.capabilities.update(
                gpu=self.gpu, gpu_name=info.get("name"), gpu_mem_total_mb=info.get("mem_total_mb"),
                gpu_mem_free_mb=info.get("mem_free_mb"), nvenc=False,
                gpu_hint=None if found else hardware.NO_GPU_HINT)
        if found:
            self.m.log(f"GPU detected: {info['name']} ({info.get('mem_free_mb')} of {info.get('mem_total_mb')} MB free)")
            return None
        self.m.log(hardware.NO_GPU_HINT)
        return "CPU runtime (no GPU attached)"

    def ffmpeg(self, install_optional=True):
        if not (shutil.which("ffmpeg") and shutil.which("ffprobe")):
            self.m.progress("Installing ffmpeg", 20)
            self.m.command(["apt-get", "update", "-qq"], timeout=300)
            self.m.command(["apt-get", "install", "-y", "-qq", "ffmpeg"], timeout=300)
        self.m.progress("Checking ffmpeg & ffprobe", 65)
        ffv = subprocess.run(["ffmpeg", "-version"], capture_output=True, text=True, timeout=10)
        fpv = subprocess.run(["ffprobe", "-version"], capture_output=True, text=True, timeout=10)
        if ffv.returncode != 0 or fpv.returncode != 0:
            raise RuntimeError("ffmpeg or ffprobe is not runnable")
        ff_line = (ffv.stdout or "").splitlines()[0] if ffv.stdout else "ffmpeg"
        fp_line = (fpv.stdout or "").splitlines()[0] if fpv.stdout else "ffprobe"
        enc = subprocess.run(["ffmpeg", "-hide_banner", "-encoders"], capture_output=True, text=True, timeout=10)
        if "libx264" not in (enc.stdout or ""):
            raise RuntimeError("ffmpeg build lacks libx264 encoder")
        has_gpu = self.gpu or bool(self.m.capabilities.get("gpu"))
        usable, reason = hardware.nvenc_test() if has_gpu else (False, "no GPU allocated")
        self.nvenc = usable
        with self.m.lock:
            self.m.capabilities.update(ffmpeg_version=ff_line, ffprobe_version=fp_line, nvenc=usable,
                                       nvenc_reason=reason)
        self.m.log(f"Verified {ff_line}")
        self.m.log("NVENC test encode succeeded" if usable else f"NVENC not usable ({reason}); encoding uses libx264")

    def dependencies(self, install_optional=True):
        self.cache.mkdir(parents=True, exist_ok=True)
        env = dict(os.environ, PIP_CACHE_DIR=str(self.cache), PYTHONUNBUFFERED="1")
        names = list(self.m.deps.packages)
        with self.m.lock:
            self.m.current["sub"] = children = [row(k, k.replace("_", " ")) for k in names]

        def pip_install(argv):
            self.m.command(argv, timeout=900, env=env)

        failures = []
        for i, name in enumerate(names):
            child = children[i]
            start = time.time()
            with self.m.lock:
                child.update(state="running", started_at=start)
            self.m.progress(f"Checking {name}", round(100 * i / len(names)))
            record = self.m.deps.ensure(name, pip_install if install_optional else None)
            if record["state"] == depstate.INSTALLED:
                state = "done" if record.get("installed_now") else "skipped"
                message = record["version"]
            elif record["state"] == depstate.FAILED:
                state, message = "failed", record["error"]
                failures.append(f"{name}: {record['error']}")
            else:
                state, message = "skipped", "not installed"
            with self.m.lock:
                self.m.capabilities[f"{name}_version"] = record["version"]
                child.update(state=state, percent=100, message=message, took_s=round(time.time() - start, 2))
        if failures:
            raise RuntimeError(" ; ".join(failures))

    def verify(self, install_optional=True):
        self.m.progress("Running final toolchain checks", 50)
        for prog in ("ffmpeg", "ffprobe"):
            if not shutil.which(prog):
                raise RuntimeError(f"{prog} missing from PATH")
        for name, record in self.m.deps.snapshot()["packages"].items():
            if record["state"] == depstate.INSTALLED:
                version, error = self.m.deps.check(name)
                if not version:
                    raise RuntimeError(f"{name} stopped importing: {error}")
        with self.m.lock:
            self.m.capabilities["cuda"] = bool(hardware.cuda_info()["ctranslate2_devices"])

    def download_engine(self, install_optional=True):
        if self.m.deps.items.get("libtorrent", {}).get("state") != depstate.INSTALLED:
            return "Optional download engine not installed"
        from . import torrent  # no session is opened here: that stays behind the acknowledgement
        error = torrent._load_lt()
        if error or not hasattr(torrent.lt, "session"):
            raise RuntimeError(f"download engine failed to initialize: {error or 'no session class'}")

    def processing_engine(self, install_optional=True):
        test = subprocess.run(
            ["ffmpeg", "-hide_banner", "-loglevel", "error", "-f", "lavfi", "-i", "color=s=128x128:d=0.2",
             "-c:v", "libx264", "-preset", "ultrafast", "-f", "null", "-"],
            capture_output=True, text=True, timeout=60)
        if test.returncode != 0:
            raise RuntimeError(f"CPU test encode failed: {test.stderr.strip()[-300:]}")
        self.m.log(f"Processing engine ready (video encoder: {'h264_nvenc' if self.nvenc else 'libx264'})")
