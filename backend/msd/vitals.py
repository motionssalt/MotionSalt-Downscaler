"""One-second vitals (keep-alive round, K2): the phone-side black box.

Every second a daemon thread reads a handful of cheap counters and publishes one tiny `vitals` event on
the bus (see `EventBus.emit_vitals`). The phone keeps the last ~15 minutes, so when the session goes
silent the last second before the silence is already on the phone.

It only reads: it never touches the tunnel, the server or a worker, never blocks (no subprocess, no
network, no disk write; the GPU number comes from the existing background cache) and never raises.
Each frame is a few hundred bytes. Nothing in it is secret: no token, no address, no directory path;
log lines are passed through the same redaction as the black box and are only sent when they changed.
"""
import os
import threading
import time

from .blackbox import clean_line

INTERVAL_S = 1.0
GPU_MAX_AGE_S = 5.0     # nvidia-smi is a subprocess: sample it more rarely than the second tick
DISK_EVERY_S = 10.0
LOG_LINES = 3
LOG_CHARS = 70
EXC_CHARS = 90
MAX_BYTES = 700         # hard cap for one frame; log/exc are trimmed first
_QUIET_KINDS = ("heartbeat", "progress", "vitals")


class VitalsSampler:
    def __init__(self, ctx, redact=None, interval=INTERVAL_S, clock=time.monotonic, wall=time.time):
        self.ctx, self.interval, self.clock, self.wall = ctx, interval, clock, wall
        self.redact = redact or (lambda t: t)
        self.tunnel = lambda: {}          # set by colab.run: {"alive", "provider", "restarts", "exit_code"}
        self.samples = 0
        self.last = None
        self._exc = None
        self._scanned = 0
        self._log_seq = -1
        self._disk = (0.0, None)
        self._halt = threading.Event()
        self._thread = None

    # -- helpers ----------------------------------------------------------------------------------
    @staticmethod
    def _safe(fn, default=None):
        try:
            return fn()
        except Exception:  # noqa: BLE001 - a probe problem must never stop the sampler
            return default

    def _job(self):
        jobs = self.ctx.jobs
        ident = jobs.active_job_id()
        if not ident:
            return None
        row = jobs.get(ident)
        return {"id": str(ident)[:8], "st": ((row.get("stage") or {}).get("title") or "")[:24],
                "p": round((row.get("progress") or {}).get("pct") or 0, 1)}

    def _scan(self):
        """Last error text and the last few meaningful log lines (only when something new was logged)."""
        bus = self.ctx.bus
        last = bus.last_seq
        if last == self._scanned:
            return None
        evs = bus.since(max(self._scanned, last - 60), 60)
        self._scanned = last
        for e in evs:
            if e.get("level") == "error":
                self._exc = clean_line(e.get("message", ""), self.redact, EXC_CHARS)
        lines = [e for e in evs if e.get("kind") not in _QUIET_KINDS and e.get("level") != "debug"]
        if not lines or lines[-1]["seq"] == self._log_seq:
            return None
        self._log_seq = lines[-1]["seq"]
        return [clean_line(f"{e.get('stage') or e.get('source')}: {e.get('message')}", self.redact, LOG_CHARS)
                for e in lines[-LOG_LINES:]]

    def _disk_free(self):
        now = self.clock()
        if now - self._disk[0] >= DISK_EVERY_S or self._disk[1] is None:
            self._disk = (now, self._safe(self.ctx.probes.disk_free_gb))
        return self._disk[1]

    # -- one sample -------------------------------------------------------------------------------
    def sample(self):
        ctx = self.ctx
        used, total = self._safe(ctx.probes.ram, (0, 0))
        probes = ctx.probes
        gpu = self._safe(lambda: getattr(probes, "cached_gpu", probes.gpu)(max_age=GPU_MAX_AGE_S)
                         if hasattr(probes, "cached_gpu") else probes.gpu())
        tun = self._safe(self.tunnel, {}) or {}
        beat = self._safe(lambda: ctx.heartbeat.last_beat_ts)
        job = self._safe(self._job)
        now = self.wall()
        d = {"t": int(now), "up": int(now - ctx.started), "busy": 1 if job else 0, "job": job,
             "ram": [used, total],
             "gpu": [gpu.get("mem_used_mb"), gpu.get("mem_total_mb")] if gpu else None,
             "disk": self._disk_free(),
             "load": self._safe(lambda: round(os.getloadavg()[0], 2)),
             "mem": self._safe(lambda: ctx.memguard.level),
             "cf": [1 if tun.get("alive", True) else 0, int(tun.get("restarts") or 0)],
             "hb": round(now - beat, 1) if beat else None,
             "lag": self._safe(lambda: ctx.keepalive.last_lag_ms)}
        if tun.get("alive") is False and tun.get("exit_code") is not None:
            d["cfx"] = tun.get("exit_code")
        lines = self._safe(self._scan)
        if lines is not None:
            d["log"] = lines
        if self._exc:
            d["exc"] = self._exc
        d = {k: v for k, v in d.items() if v is not None}
        self._fit(d)
        return d

    @staticmethod
    def _fit(d):
        import json
        while len(json.dumps(d, separators=(",", ":"))) > MAX_BYTES and (d.get("log") or d.get("exc")):
            if d.get("log"):
                d["log"].pop(0)
                if not d["log"]:
                    del d["log"]
            else:
                del d["exc"]

    def tick(self):
        try:
            d = self.sample()
            self.last = d
            self.samples += 1
            self.ctx.bus.emit_vitals(d)
        except Exception:  # noqa: BLE001
            pass

    # -- thread -----------------------------------------------------------------------------------
    def start(self):
        if self._thread is not None:
            return

        def loop():
            nxt = self.clock()
            while not self._halt.is_set():
                self.tick()
                nxt += self.interval
                wait = nxt - self.clock()
                if wait < -self.interval:     # fell far behind (machine starved): do not burst, resync
                    nxt = self.clock()
                    wait = 0
                if self._halt.wait(max(0.0, wait)):
                    return

        self._thread = threading.Thread(target=loop, daemon=True, name="msd-vitals")
        self._thread.start()

    def stop(self):
        self._halt.set()
        if self._thread:
            self._thread.join(2)
