"""GPU / CPU / RAM / disk probes. No heavy imports (no torch/numpy/cv2)."""
import os
import shutil
import subprocess
import threading
import time


class Probes:
    def __init__(self, disk_path="/content"):
        self.disk_path = disk_path if os.path.isdir(disk_path) else "/"
        self._cpu_prev = None
        self._proc_prev = {}
        self._gpu_lock = threading.Lock()
        self._gpu_pending = False
        self._gpu_value = None
        self._gpu_checked = 0.0

    def cached_gpu(self, max_age=2.0):
        # nvidia-smi is a subprocess and may take its full timeout on a stuck
        # driver. It must never delay event emission or the async API loop.
        with self._gpu_lock:
            if not self._gpu_pending and time.monotonic()-self._gpu_checked >= max_age:
                self._gpu_pending = True
                threading.Thread(target=self._refresh_gpu, daemon=True, name='msd-gpu-probe').start()
            return self._gpu_value

    def _refresh_gpu(self):
        try:
            value=self.gpu()
        except Exception:
            value=None
        with self._gpu_lock:
            self._gpu_value=value
            self._gpu_checked=time.monotonic()
            self._gpu_pending=False

    def gpu(self):
        try:
            r = subprocess.run(
                ["nvidia-smi",
                 "--query-gpu=name,memory.total,memory.used,utilization.gpu,temperature.gpu",
                 "--format=csv,noheader,nounits"],
                capture_output=True, text=True, timeout=4)
            if r.returncode != 0 or not r.stdout.strip():
                return None
            p = [x.strip() for x in r.stdout.strip().splitlines()[0].split(",")]
            f = lambda s: float(s) if s.replace(".", "", 1).isdigit() else None  # noqa: E731
            return {"name": p[0], "mem_total_mb": f(p[1]), "mem_used_mb": f(p[2]),
                    "util": f(p[3]), "temp_c": f(p[4])}
        except Exception:  # noqa: BLE001
            return None

    def cpu_pct(self):
        try:
            with open("/proc/stat") as f:
                v = [int(x) for x in f.readline().split()[1:8]]
            idle, total = v[3] + v[4], sum(v)
            prev, self._cpu_prev = self._cpu_prev, (idle, total)
            if not prev:
                return 0.0
            dt, di = total - prev[1], idle - prev[0]
            return round(100.0 * (dt - di) / dt, 1) if dt > 0 else 0.0
        except Exception:  # noqa: BLE001
            return 0.0

    def ram(self):
        try:
            m = {}
            with open("/proc/meminfo") as f:
                for line in f:
                    k, v = line.split(":", 1)
                    m[k] = int(v.split()[0])
            tot = m["MemTotal"] / 1024
            used = tot - m.get("MemAvailable", m.get("MemFree", 0)) / 1024
            return round(used), round(tot)
        except Exception:  # noqa: BLE001
            return 0, 0

    def disk_free_gb(self):
        try:
            return round(shutil.disk_usage(self.disk_path).free / 1e9, 2)
        except Exception:  # noqa: BLE001
            return None

    def tree_cpu_pct(self, pid):
        """CPU% of a process and its descendants since the previous call."""
        if not pid:
            return 0.0
        try:
            kids = {}
            for d in os.listdir("/proc"):
                if d.isdigit():
                    try:
                        with open(f"/proc/{d}/stat") as f:
                            s = f.read()
                        rest = s[s.rindex(")") + 2:].split()
                        kids.setdefault(int(rest[1]), []).append((int(d), int(rest[11]) + int(rest[12])))
                    except Exception:  # noqa: BLE001
                        continue
            todo, ticks, seen = [pid], 0, set()
            while todo:
                p = todo.pop()
                if p in seen:
                    continue
                seen.add(p)
                try:
                    with open(f"/proc/{p}/stat") as f:
                        s = f.read()
                    rest = s[s.rindex(")") + 2:].split()
                    ticks += int(rest[11]) + int(rest[12])
                except Exception:  # noqa: BLE001
                    pass
                todo.extend(c for c, _ in kids.get(p, []))
            now = time.time()
            prev = self._proc_prev.get(pid)
            self._proc_prev[pid] = (now, ticks)
            if not prev or now <= prev[0]:
                return 0.0
            hz = os.sysconf("SC_CLK_TCK")
            return round(100.0 * ((ticks - prev[1]) / hz) / (now - prev[0]), 1)
        except Exception:  # noqa: BLE001
            return 0.0
