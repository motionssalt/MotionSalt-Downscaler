"""Activity registry, heartbeat emitter and watchdog (the 'never silent' guarantee)."""
import threading
import time

DEFAULT_INTERVAL = 3.5
QUIET_AFTER = 45.0
STALL_AFTER = 180.0
GPU_BUSY_PCT = 5.0
CPU_BUSY_PCT = 15.0


def evaluate_watchdog(since_output, alive, gpu_util, worker_cpu,
                      quiet_after=QUIET_AFTER, stall_after=STALL_AFTER):
    if not alive:
        return "dead"
    if since_output <= quiet_after:
        return "working"
    busy = (gpu_util or 0) >= GPU_BUSY_PCT or (worker_cpu or 0) >= CPU_BUSY_PCT
    if busy:
        return "quiet"
    if since_output >= stall_after:
        return "stalled"
    return "quiet"


class Activity:
    """Tracks what is currently running so the heartbeat knows when to beat."""

    def __init__(self):
        self._lock = threading.Lock()
        self.tasks = {}
        self.kick = threading.Event()

    def begin(self, name, stage="", alive_fn=None, pid_fn=None):
        with self._lock:
            self.tasks[name] = {"name": name, "stage": stage, "started": time.time(),
                                "alive_fn": alive_fn, "pid_fn": pid_fn, "ffmpeg": None}
        self.kick.set()

    def update(self, name, **kw):
        with self._lock:
            if name in self.tasks:
                self.tasks[name].update(kw)

    def end(self, name):
        with self._lock:
            self.tasks.pop(name, None)

    def active(self):
        with self._lock:
            return bool(self.tasks)

    def snapshot(self):
        with self._lock:
            return [dict(t) for t in self.tasks.values()]


class Heartbeat(threading.Thread):
    def __init__(self, bus, activity, probes, interval=DEFAULT_INTERVAL,
                 quiet_after=QUIET_AFTER, stall_after=STALL_AFTER):
        super().__init__(daemon=True, name="msd-heartbeat")
        self.bus, self.activity, self.probes = bus, activity, probes
        self.interval, self.quiet_after, self.stall_after = interval, quiet_after, stall_after
        self._halt = threading.Event()
        self.state = "idle"
        self.last_beat_ts = None

    def stop(self):
        self._halt.set()
        self.activity.kick.set()

    def run(self):
        while not self._halt.is_set():
            self.activity.kick.wait(self.interval)
            if self._halt.is_set():
                return
            kicked = self.activity.kick.is_set()
            self.activity.kick.clear()
            if self.activity.active():
                try:
                    self.beat()
                except Exception as e:  # noqa: BLE001
                    self.bus.emit("warn", "system", "heartbeat", f"heartbeat error: {e}")
                if kicked:
                    # a new task started: make sure we beat again after a full interval
                    continue
            elif self.state != "idle":
                self.state = "idle"

    def beat(self):
        now = time.time()
        self.last_beat_ts = now
        tasks = self.activity.snapshot()
        gpu = getattr(self.probes, "cached_gpu", self.probes.gpu)()
        alive = True
        pid = None
        for t in tasks:
            fn = t.get("alive_fn")
            if fn is not None:
                try:
                    alive = alive and bool(fn())
                except Exception:  # noqa: BLE001
                    alive = False
            if t.get("pid_fn"):
                try:
                    pid = t["pid_fn"]() or pid
                except Exception:  # noqa: BLE001
                    pass
        wcpu = self.probes.tree_cpu_pct(pid) if pid else 0.0
        since = max(0.0, now - self.bus.last_output_ts)
        new_state = evaluate_watchdog(since, alive, (gpu or {}).get("util"), wcpu,
                                      self.quiet_after, self.stall_after)
        ram_used, ram_total = self.probes.ram()
        main = tasks[0] if tasks else {}
        ff = next((t["ffmpeg"] for t in tasks if t.get("ffmpeg")), None)
        data = {"stage": main.get("stage", ""), "task": main.get("name", ""),
                "elapsed_s": round(now - min(t["started"] for t in tasks), 1) if tasks else 0,
                "since_output_s": round(since, 1), "worker_alive": alive, "watchdog": new_state,
                "gpu": gpu, "cpu_pct": self.probes.cpu_pct(), "ram_used_mb": ram_used,
                "ram_total_mb": ram_total, "disk_free_gb": self.probes.disk_free_gb()}
        if ff:
            data["ffmpeg"] = ff
        msg = (f"working: {main.get('stage') or main.get('name')} | last output {since:.0f}s ago"
               + (f" | GPU {gpu['util']:.0f}%" if gpu and gpu.get("util") is not None else ""))
        self.bus.emit("debug", "system", main.get("stage", ""), msg, data=data, kind="heartbeat")
        if new_state != self.state:
            old, self.state = self.state, new_state
            lvl = {"working": "info", "quiet": "info", "stalled": "warn", "dead": "error"}[new_state]
            text = {"working": "Engine is working.",
                    "quiet": f"No output for {since:.0f}s, but the machine is busy ({_busy(gpu, wcpu)}) so the engine is still working.",
                    "stalled": f"No output and no GPU/CPU activity for {since:.0f}s: the engine may be stuck.",
                    "dead": "The worker process is gone."}[new_state]
            self.bus.emit(lvl, "system", main.get("stage", ""), text,
                          data={"state": new_state, "previous": old, "since_output_s": round(since, 1),
                                "gpu_util": (gpu or {}).get("util"), "worker_cpu": wcpu},
                          kind="watchdog")
        return data


def _busy(gpu, wcpu):
    bits = []
    if gpu and gpu.get("util") is not None:
        bits.append(f"GPU at {gpu['util']:.0f}%")
    if wcpu:
        bits.append(f"worker CPU {wcpu:.0f}%")
    return ", ".join(bits) or "activity detected"
