"""Black box recorder: small redacted snapshots sent off the machine to the rendezvous Worker.

Outbound only, from a daemon thread with short timeouts; every failure is swallowed. It never touches
the tunnel or the API server. Snapshots hold no token, connection code, address or directory path.
"""
import atexit
import json
import os
import re
import signal
import sys
import threading
import time
import urllib.request

DEFAULT_RV_URL = "https://msd-rendezvous.motionssalt.workers.dev"
INTERVAL_S = 600.0  # at most 1 periodic heartbeat per 10 minutes (1,000/day KV write budget)
MAX_DIAG = 5500
LINES = 20
_URL = re.compile(r"\b(?:https?|wss?)://[^\s'\"]+")
# tunnel addresses also appear without a scheme
_HOST = re.compile(r"\b[\w-]+(?:\.[\w-]+)*\.(?:trycloudflare\.com|pinggy\.(?:link|net|online|io)|lhr\.life|localhost\.run)\b", re.I)
_DIRS = re.compile(r"(?<![\w.\]])/(?:[^/\n'\":]+/)+")
_OOM = re.compile(r"MemoryError|out of memory|Cannot allocate memory|std::bad_alloc|\boom\b", re.I)


def rv_url_from_env():
    return os.environ.get("MSD_RV_URL", DEFAULT_RV_URL).rstrip("/")


def clean_line(text, redact, limit=160):
    text = redact(str(text))
    text = _HOST.sub("[url]", _URL.sub("[url]", text))
    return _DIRS.sub("", text)[:limit]


class Rendezvous:
    def __init__(self, base, session_id, token, timeout=5.0):
        self.base, self.session_id, self.token, self.timeout = base.rstrip("/"), session_id, token, timeout

    def put(self, url, diag=None, timeout=None):
        """True when the Worker accepted the request. Never raises."""
        if not self.base:
            return False
        try:
            body = {"url": url, "ts": time.time()}
            if diag is not None:
                body["diag"] = diag
            req = urllib.request.Request(
                f"{self.base}/v1/s/{self.session_id}", data=json.dumps(body).encode(), method="PUT",
                headers={"Authorization": "Bearer " + self.token, "Content-Type": "application/json",
                         "User-Agent": "MotionSalt-Colab/2"})
            with urllib.request.urlopen(req, timeout=timeout or self.timeout) as r:
                return 200 <= r.status < 300
        except Exception:  # noqa: BLE001 - a Worker problem must never affect the session
            return False


class BlackBox:
    def __init__(self, ctx, rendezvous, redact, interval=INTERVAL_S):
        self.ctx, self.rv, self.redact, self.interval = ctx, rendezvous, redact, interval
        self.url = None
        self.tunnel = lambda: {}
        self.cf_lines = lambda: []
        self.last_exception = None
        self.oom = False
        self.finished = False
        self._scanned = 0
        self._halt = threading.Event()
        self._wake = threading.Event()
        self._thread = None
        self._undo = []

    # --- snapshot -----------------------------------------------------------------------------
    def _safe(self, fn, default=None):
        try:
            return fn()
        except Exception:  # noqa: BLE001
            return default

    def _job(self):
        jobs = self.ctx.jobs
        ident = jobs.active_job_id()
        if not ident:
            return None
        row = jobs.get(ident)
        p = row.get("progress") or {}
        return {"id": ident, "stage": (row.get("stage") or {}).get("title"), "pct": round(p.get("pct") or 0, 1),
                "frame": p.get("frame"), "frames": p.get("frames")}

    def _scan_events(self):
        last = self.ctx.bus.last_seq
        for e in self.ctx.bus.since(max(self._scanned, last - 500), 500):
            msg = e.get("message", "")
            if e.get("level") == "error":
                self.last_exception = clean_line(msg, self.redact, 240)
            if e.get("stage") != "memory" and _OOM.search(msg):
                self.oom = True
        self._scanned = last
        return [clean_line(f"{e.get('level')} {e.get('stage')}: {e.get('message')}", self.redact)
                for e in self.ctx.bus.since(max(0, last - LINES), LINES)]

    def snapshot(self, reason=None):
        log = self._safe(self._scan_events, []) or []
        job = self._safe(self._job)
        used, total = self._safe(self.ctx.probes.ram, (0, 0))
        gpu = self._safe(self.ctx.probes.cached_gpu)
        diag = {
            "t": int(time.time()), "uptime_s": int(time.time() - self.ctx.started),
            "busy": job is not None, "job": job,
            "ram_mb": [used, total],
            "gpu_mb": [gpu.get("mem_used_mb"), gpu.get("mem_total_mb")] if gpu else None,
            "disk_free_gb": self._safe(self.ctx.probes.disk_free_gb),
            "load": self._safe(lambda: round(os.getloadavg()[0], 2)),
            "mem_level": self._safe(lambda: self.ctx.memguard.level),
            "tunnel": self._safe(self.tunnel, {}),
            "oom": self.oom, "exc": self.last_exception,
            "cf": [clean_line(x, self.redact) for x in (self._safe(self.cf_lines, []) or [])][-LINES:],
            "log": log[-LINES:],
        }
        if reason:
            diag.update(final=True, reason=reason)
        while len(json.dumps(diag)) > MAX_DIAG and (diag["cf"] or diag["log"]):
            (diag["cf"] if len(diag["cf"]) > len(diag["log"]) else diag["log"]).pop(0)
        return diag

    # --- sending ------------------------------------------------------------------------------
    def send(self, reason=None, timeout=None):
        if not self.url:
            return False
        return bool(self._safe(lambda: self.rv.put(self.url, self.snapshot(reason), timeout=timeout), False))

    def start(self):
        def loop():
            while not self._halt.is_set():
                self._wake.wait(self.interval)
                self._wake.clear()
                if not self._halt.is_set():
                    self.send()

        self._thread = threading.Thread(target=loop, daemon=True, name="msd-blackbox")
        self._thread.start()

    def poke(self):
        """Send soon (for example right after the address changed)."""
        self._wake.set()

    def final(self, reason, wait=3.0):
        """Best-effort last words, once, bounded in time."""
        if self.finished:
            return
        self.finished = True
        t = threading.Thread(target=self.send, kwargs={"reason": reason, "timeout": wait}, daemon=True)
        t.start()
        t.join(wait)

    def stop(self):
        self._halt.set()
        self._wake.set()
        for undo in reversed(self._undo):
            self._safe(undo)
        self._undo = []

    def install_handlers(self):
        atexit.register(self.final, "atexit")
        self._undo.append(lambda: atexit.unregister(self.final))

        def crashed(exc):
            if isinstance(exc, MemoryError):
                self.oom = True
            self.last_exception = clean_line(f"{type(exc).__name__}: {exc}", self.redact, 240)

        old_hook, old_thook = sys.excepthook, threading.excepthook

        def hook(kind, exc, tb):
            crashed(exc)
            self.final("crash")
            old_hook(kind, exc, tb)

        def thook(args):
            # a dead background thread is recorded but does not end the session
            crashed(args.exc_value or args.exc_type())
            self.poke()
            old_thook(args)

        sys.excepthook, threading.excepthook = hook, thook
        self._undo.append(lambda: setattr(sys, "excepthook", old_hook))
        self._undo.append(lambda: setattr(threading, "excepthook", old_thook))

        if threading.current_thread() is not threading.main_thread():
            return
        for num, name in ((signal.SIGTERM, "sigterm"), (signal.SIGINT, "sigint")):
            old = signal.getsignal(num)

            def handler(signum, frame, old=old, name=name):
                self.final(name)
                if callable(old):
                    old(signum, frame)
                elif old == signal.SIG_DFL:
                    signal.signal(signum, signal.SIG_DFL)
                    os.kill(os.getpid(), signum)

            signal.signal(num, handler)
            self._undo.append(lambda num=num, old=old: signal.signal(num, old))
