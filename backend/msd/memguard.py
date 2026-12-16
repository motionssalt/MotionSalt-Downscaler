"""Memory guard: shed optional load first, then slow the pipeline, and always say why.

Colab kills the whole runtime when system RAM runs out, and the app cannot tell that from a dead
tunnel. The guard watches system RAM (MemAvailable) and the resident size of our process tree and
reacts in this order, logging every step to the event bus (and so to the black box):

1. high:     refuse new previews, drop finished previews, run the garbage collector.
2. critical: additionally freeze the engine process group in short slices (SIGSTOP/SIGCONT) so
             page cache and encoder queues can drain, never longer than `max_pause_s` per minute.

It never kills a job and never raises.
"""
import gc
import os
import threading
import time

HIGH_USED = 0.80       # fraction of total RAM in use
CRITICAL_USED = 0.90
MIN_AVAILABLE_MB = 1536  # critical when less than this is available, whatever the fraction


def level_for(used_mb, total_mb, high=HIGH_USED, critical=CRITICAL_USED, min_available_mb=MIN_AVAILABLE_MB):
    """Pure decision function (unit tested): 'ok' | 'high' | 'critical'."""
    if not total_mb:
        return "ok"
    frac = used_mb / total_mb
    if frac >= critical or (total_mb - used_mb) < min_available_mb:
        return "critical"
    if frac >= high:
        return "high"
    return "ok"


def tree_rss_mb(pid):
    """Resident set of a process and all its descendants, in MiB (0 when unknown)."""
    if not pid:
        return 0.0
    try:
        kids = {}
        for d in os.listdir("/proc"):
            if not d.isdigit():
                continue
            try:
                with open(f"/proc/{d}/stat") as f:
                    s = f.read()
                kids.setdefault(int(s[s.rindex(")") + 2:].split()[1]), []).append(int(d))
            except Exception:  # noqa: BLE001
                continue
        todo, seen, pages = [int(pid)], set(), 0
        while todo:
            p = todo.pop()
            if p in seen:
                continue
            seen.add(p)
            try:
                with open(f"/proc/{p}/statm") as f:
                    pages += int(f.read().split()[1])
            except Exception:  # noqa: BLE001
                pass
            todo.extend(kids.get(p, []))
        return round(pages * os.sysconf("SC_PAGE_SIZE") / 1048576, 1)
    except Exception:  # noqa: BLE001
        return 0.0


class MemoryGuard(threading.Thread):
    def __init__(self, ctx, interval=2.0, max_pause_s=20.0, pause_slice=1.5, clock=time.monotonic):
        super().__init__(daemon=True, name="msd-memguard")
        self.ctx, self.interval, self.max_pause_s, self.pause_slice = ctx, interval, max_pause_s, pause_slice
        self.clock = clock
        self.level = "ok"
        self.peak_used_mb = 0
        self.peak_tree_mb = 0.0
        self.shed_count = 0
        self.paused_total_s = 0.0
        self._pause_window = []
        self._halt = threading.Event()

    def stop(self):
        self._halt.set()

    def optional_load_allowed(self):
        """Previews and other optional work only run while memory is comfortable."""
        return self.level == "ok"

    def run(self):
        while not self._halt.wait(self.interval):
            try:
                self.step()
            except Exception as exc:  # noqa: BLE001 - the guard must never take the process down
                try:
                    self.ctx.bus.warn("system", "memory", f"memory guard error: {type(exc).__name__}")
                except Exception:  # noqa: BLE001
                    pass

    def step(self):
        used, total = self.ctx.probes.ram()
        self.peak_used_mb = max(self.peak_used_mb, used)
        tree = tree_rss_mb(os.getpid())
        self.peak_tree_mb = max(self.peak_tree_mb, tree)
        new = level_for(used, total)
        if new != self.level:
            old, self.level = self.level, new
            lvl = {"ok": "info", "high": "warn", "critical": "error"}[new]
            text = {"ok": "Memory use is back to normal.",
                    "high": f"System memory is high ({used}/{total} MB): pausing optional work such as previews.",
                    "critical": f"System memory is critical ({used}/{total} MB): slowing the pipeline to avoid a crash."}[new]
            self.ctx.bus.emit(lvl, "system", "memory", text,
                              data={"level": new, "previous": old, "ram_used_mb": used, "ram_total_mb": total,
                                    "server_rss_mb": tree}, kind="state")
        if new in ("high", "critical"):
            self.shed()
        if new == "critical":
            self.slow_down()
        return new

    def shed(self):
        n = 0
        try:
            n = self.ctx.sources.shed_optional()
        except Exception:  # noqa: BLE001
            pass
        gc.collect()
        if n:
            self.shed_count += n
            self.ctx.bus.warn("system", "memory", f"Freed {n} finished preview(s) to save memory.")

    def slow_down(self):
        now = self.clock()
        self._pause_window = [t for t in self._pause_window if now - t[0] < 60]
        used_in_window = sum(t[1] for t in self._pause_window)
        if used_in_window + self.pause_slice > self.max_pause_s:
            return False
        engine = getattr(self.ctx, "engine", None)
        if engine is None or not engine.pid():
            return False
        ok = engine.pause_for(self.pause_slice, still_wanted=lambda: not self._halt.is_set())
        if ok:
            self._pause_window.append((now, self.pause_slice))
            self.paused_total_s += self.pause_slice
            self.ctx.bus.warn("system", "memory", f"Paused the engine for {self.pause_slice:.1f}s (memory critical).")
        return ok
