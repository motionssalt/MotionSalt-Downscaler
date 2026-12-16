"""Central event bus: ring buffer + JSONL file + monotonic seq + async waiters."""
import asyncio
import collections
import json
import os
import queue
import re
import threading
import time

LEVELS = ("debug", "info", "warn", "error", "success")
SOURCES = ("system", "setup", "pip", "download", "engine", "ffmpeg", "gpu", "app")
VITALS_KEEP = 120  # one-second samples kept for replay (two minutes), never more
OUTPUT_KINDS = ("log", "progress")  # kinds that count as "real output" for the watchdog
_TOKEN_PATTERNS = re.compile(r"\b(?:github_pat_[A-Za-z0-9_]{20,}|gh[pousr]_[A-Za-z0-9_]{20,})\b")


class EventBus:
    def __init__(self, session_id, log_dir=None, ring_size=20000):
        self.session_id = session_id
        self._lock = threading.RLock()
        self._buf = []
        self._first_seq = 1
        self._seq = 0
        self._ring = max(100, int(ring_size))
        self._waiters = []
        self._secrets = set()
        self.last_output_ts = time.time()
        self.last_output_seq = 0
        self.path = None
        self._fh = None
        self._q = None
        self._writer = None
        self.dropped_writes = 0
        # Vitals are ephemeral: own counter, own tiny bounded buffer. They never enter the replay ring or
        # the JSONL file, so an idle session cannot push real log lines out of either.
        self._vseq = 0
        self._vitals = collections.deque(maxlen=VITALS_KEEP)
        if log_dir:
            os.makedirs(log_dir, exist_ok=True)
            self.path = os.path.join(log_dir, f"session-{session_id}.jsonl")
            self._fh = open(self.path, "a", encoding="utf-8")
            # Disk writes happen on a writer thread: a slow disk must never hold the bus lock
            # (which the event loop needs) and never block the thread that emits an event.
            self._q = queue.Queue(maxsize=50000)
            self._writer = threading.Thread(target=self._write_loop, daemon=True, name="msd-log-writer")
            self._writer.start()

    # ---- secrets never reach logs
    def add_secret(self, s):
        if s and len(s) >= 6:
            self._secrets.add(s)

    def _scrub(self, text):
        for s in self._secrets:
            if s in text:
                text = text.replace(s, "***")
        return _TOKEN_PATTERNS.sub("[redacted-token]", text)

    @property
    def last_seq(self):
        return self._seq

    def emit(self, level="info", source="system", stage="", message="", data=None,
             progress=None, kind="log"):
        if level not in LEVELS:
            level = "info"
        with self._lock:
            self._seq += 1
            ev = {"seq": self._seq, "ts": round(time.time(), 3), "level": level,
                  "source": source, "stage": stage or "", "kind": kind,
                  "message": self._scrub(str(message))}
            if data is not None:
                ev["data"] = data
            if progress is not None:
                ev["progress"] = progress
            self._buf.append(ev)
            if len(self._buf) > self._ring + self._ring // 4:
                drop = len(self._buf) - self._ring
                del self._buf[:drop]
                self._first_seq += drop
            if kind in OUTPUT_KINDS:
                self.last_output_ts = ev["ts"]
                self.last_output_seq = ev["seq"]
            if self._q is not None:
                try:
                    self._q.put_nowait(ev)
                except queue.Full:
                    self.dropped_writes += 1
            waiters = list(self._waiters)
        for loop, evt in waiters:
            try:
                loop.call_soon_threadsafe(evt.set)
            except RuntimeError:
                pass
        return ev

    @property
    def last_vseq(self):
        return self._vseq

    def emit_vitals(self, data):
        """Publish one sample. Frame: {"kind":"vitals","vseq":n,"ts":...,"d":{...}} (no `seq`: old apps skip it)."""
        with self._lock:
            self._vseq += 1
            ev = {"kind": "vitals", "vseq": self._vseq, "ts": round(time.time(), 3), "d": data}
            self._vitals.append(ev)
            waiters = list(self._waiters)
        for loop, evt in waiters:
            try:
                loop.call_soon_threadsafe(evt.set)
            except RuntimeError:
                pass
        return ev

    def vitals_since(self, after=None, limit=30):
        """Samples newer than `after`; with `after=None` only the latest one."""
        with self._lock:
            if after is None:
                return list(self._vitals)[-1:]
            return [v for v in self._vitals if v["vseq"] > int(after)][-max(1, int(limit)):]

    def _write_loop(self):
        while True:
            batch = [self._q.get()]
            while len(batch) < 500:
                try:
                    batch.append(self._q.get_nowait())
                except queue.Empty:
                    break
            stop = None in batch
            events = [e for e in batch if e is not None]
            fh = self._fh
            if fh and events:
                try:
                    fh.write("".join(json.dumps(e, ensure_ascii=False) + "\n" for e in events))
                    fh.flush()
                except Exception:  # noqa: BLE001
                    pass
            for _ in batch:
                self._q.task_done()
            if stop:
                return

    def flush(self, timeout=5.0):
        """Wait until queued events reached the file (used before replaying from disk)."""
        if self._q is None:
            return
        end = time.time() + timeout
        while self._q.unfinished_tasks and time.time() < end:
            time.sleep(0.01)

    def touch_output(self):
        """Record external activity (e.g. ffmpeg progress line) as real output."""
        self.last_output_ts = time.time()

    # convenience
    def info(self, source, stage, message, **kw):
        return self.emit("info", source, stage, message, **kw)

    def warn(self, source, stage, message, **kw):
        return self.emit("warn", source, stage, message, **kw)

    def error(self, source, stage, message, **kw):
        return self.emit("error", source, stage, message, **kw)

    def success(self, source, stage, message, **kw):
        return self.emit("success", source, stage, message, **kw)

    def state(self, entity, id_, state, message="", **extra):
        data = {"entity": entity, "id": id_, "state": state}
        data.update(extra)
        return self.emit("info", "system", entity, message or f"{entity} {id_}: {state}",
                         data=data, kind="state")

    def since(self, after, limit=1000):
        after = max(0, int(after))
        limit = max(1, int(limit))
        with self._lock:
            first = self._first_seq
            if after + 1 >= first:
                i = after + 1 - first
                return list(self._buf[i:i + limit])
            buf_copy = list(self._buf)
        out = []
        if self.path and os.path.exists(self.path):
            try:
                self.flush()
                with open(self.path, "r", encoding="utf-8") as f:
                    for line in f:
                        try:
                            ev = json.loads(line)
                        except ValueError:
                            continue
                        if ev["seq"] > after and ev["seq"] < first:
                            out.append(ev)
                            if len(out) >= limit:
                                return out
            except OSError:
                pass
        out.extend(buf_copy[:max(0, limit - len(out))])
        return out

    def wait_blocking(self, after, timeout):
        end = time.time() + timeout
        while time.time() < end:
            if self._seq > after:
                return True
            time.sleep(0.05)
        return self._seq > after

    async def wait_new(self, after, timeout):
        loop = asyncio.get_running_loop()
        evt = asyncio.Event()
        with self._lock:
            if self._seq > after:
                return True
            self._waiters.append((loop, evt))
        try:
            await asyncio.wait_for(evt.wait(), timeout)
            return True
        except asyncio.TimeoutError:
            return False
        finally:
            with self._lock:
                try:
                    self._waiters.remove((loop, evt))
                except ValueError:
                    pass

    def close(self):
        if self._q is not None:
            self.flush(3.0)
            try:
                self._q.put_nowait(None)
            except queue.Full:
                pass
            if self._writer:
                self._writer.join(3)
            self._q = None
        if self._fh:
            try:
                self._fh.close()
            except Exception:  # noqa: BLE001
                pass
            self._fh = None
