"""Clean, timestamped activity logger shared by every download method and the processing job.

Design (brief section "CLEAN DOWNLOAD LOGGER"):
- five severities: INFO, PROGRESS, SUCCESS, WARNING, ERROR;
- PROGRESS lines are *updated in place* (one line per key, throttled), never one line per tick;
- identical consecutive messages collapse into one line with a repeat counter;
- `status(key, text)` prints a status line only when its text changed;
- user-facing errors are short sentences; the technical detail (exception, traceback) goes to a separate
  diagnostics list that the normal interface does not show;
- nothing sensitive is ever stored: tokens, cookies, credentials, URL query strings and userinfo are scrubbed.
"""
import re
import threading
import time
import traceback

SEVERITIES = ("INFO", "PROGRESS", "SUCCESS", "WARNING", "ERROR")
_BUS_LEVEL = {"INFO": "info", "PROGRESS": "info", "SUCCESS": "success", "WARNING": "warn", "ERROR": "error"}

_SCRUBBERS = [
    (re.compile(r"(?i)(authorization\s*[:=]\s*)(bearer\s+|basic\s+)?[^\s,;]+"), r"\1***"),
    (re.compile(r"(?i)(bearer\s+)[A-Za-z0-9_\-\.=]{6,}"), r"\1***"),
    (re.compile(r"(?i)\b(set-cookie|cookie)\s*[:=]\s*[^\r\n]+"), r"\1: ***"),
    (re.compile(r"(?i)\b(token|access_token|api[_-]?key|apikey|password|passwd|secret|sig|signature|confirm|uuid)=([^&\s\"']+)"), r"\1=***"),
    (re.compile(r"\bgithub_pat_[A-Za-z0-9_]{20,}"), "***"),
    (re.compile(r"\bgh[pousr]_[A-Za-z0-9]{20,}"), "***"),
    (re.compile(r"(?i)(x-(?:downscaler|api)-token\s*:\s*)[^\s]+"), r"\1***"),
    (re.compile(r"(?i)(MSD1\.)[A-Za-z0-9_\-]{12,}"), r"\1***"),
]
_URL = re.compile(r"https?://[^\s\"'<>]+")


def safe_url(url):
    """Strip userinfo, query and fragment: signed links and tokens live there."""
    try:
        m = re.match(r"^(https?://)(?:[^/@\s]*@)?([^/?#\s]+)([^?#\s]*)", url)
        return (m.group(1) + m.group(2) + m.group(3)) if m else url
    except Exception:  # noqa: BLE001
        return "(link)"


def scrub(text):
    text = str(text)
    text = _URL.sub(lambda m: safe_url(m.group(0)), text)
    for rx, rep in _SCRUBBERS:
        text = rx.sub(rep, text)
    return text


def clock_text(ts):
    return time.strftime("%H:%M:%S", time.gmtime(ts))  # UTC, the Colab clock


class ActivityLog:
    def __init__(self, bus=None, clock=time.time, max_entries=4000, progress_min_pct=1.0,
                 progress_min_interval=1.0, bus_pct_step=5.0, max_diag=500):
        self.bus = bus
        self.clock = clock
        self.max_entries = max_entries
        self.progress_min_pct = progress_min_pct
        self.progress_min_interval = progress_min_interval
        self.bus_pct_step = bus_pct_step
        self.max_diag = max_diag
        self._lock = threading.RLock()
        self._entries = []
        self._rev = 0
        self._next_id = 0
        self._open = {}        # progress key -> entry
        self._status = {}      # status key -> last text
        self._diag = []
        self._cleared_rev = 0

    # ---- core --------------------------------------------------------------------------------
    def _new(self, level, message, scope, key=None, pct=None):
        self._rev += 1
        self._next_id += 1
        e = {"id": self._next_id, "rev": self._rev, "ts": round(self.clock(), 3), "time": clock_text(self.clock()),
             "level": level, "scope": scope or "", "message": message, "key": key, "pct": pct, "repeat": 1}
        self._entries.append(e)
        if len(self._entries) > self.max_entries:
            drop = len(self._entries) - self.max_entries
            for old in self._entries[:drop]:
                if old.get("key") and self._open.get(old["key"]) is old:
                    self._open.pop(old["key"], None)
            del self._entries[:drop]
        return e

    def _mirror(self, entry, kind="log"):
        if self.bus is None:
            return
        try:
            self.bus.emit(_BUS_LEVEL[entry["level"]], "download", entry["scope"] or "download", entry["message"],
                          data={"activity_id": entry["id"]}, kind=kind,
                          progress=({"pct": entry["pct"]} if entry.get("pct") is not None else None))
        except Exception:  # noqa: BLE001 - logging must never break a transfer
            pass

    def log(self, level, message, scope=None):
        level = level if level in SEVERITIES else "INFO"
        message = scrub(message)
        with self._lock:
            last = self._entries[-1] if self._entries else None
            if last and last["level"] == level and last["message"] == message and last["scope"] == (scope or "") \
                    and last.get("key") is None:
                last["repeat"] += 1
                self._rev += 1
                last["rev"] = self._rev
                return last
            if level != "PROGRESS":
                pass
            e = self._new(level, message, scope)
        self._mirror(e)
        return e

    def info(self, message, scope=None):
        return self.log("INFO", message, scope)

    def success(self, message, scope=None):
        return self.log("SUCCESS", message, scope)

    def warning(self, message, scope=None):
        return self.log("WARNING", message, scope)

    def error(self, message, scope=None, exc=None, detail=None):
        """`message` is the plain sentence the user sees; `exc`/`detail` only go to diagnostics."""
        if exc is not None or detail:
            self.diag(message, exc=exc, detail=detail)
        return self.log("ERROR", message, scope)

    # ---- state-change-only status lines --------------------------------------------------------
    def status(self, key, message, scope=None, level="INFO"):
        message = scrub(message)
        with self._lock:
            if self._status.get(key) == message:
                return None
            self._status[key] = message
        return self.log(level, message, scope)

    def forget_status(self, key):
        with self._lock:
            self._status.pop(key, None)

    # ---- progress lines updated in place ---------------------------------------------------------
    def progress(self, key, message, pct=None, scope=None, force=False):
        message = scrub(message)
        now = self.clock()
        with self._lock:
            e = self._open.get(key)
            if e is None:
                e = self._new("PROGRESS", message, scope, key=key, pct=pct)
                e["_t"] = now
                e["_bus_pct"] = pct if pct is not None else -1e9
                self._open[key] = e
                emit = True
            else:
                moved = pct is not None and (e["pct"] is None or abs(pct - e["pct"]) >= self.progress_min_pct)
                timed = now - e.get("_t", 0) >= self.progress_min_interval
                if not force and not (moved and timed):
                    return e
                if e["message"] == message and e["pct"] == pct:
                    return e
                e["message"], e["pct"], e["_t"] = message, pct, now
                self._rev += 1
                e["rev"] = self._rev
                emit = pct is None or abs((pct or 0) - e["_bus_pct"]) >= self.bus_pct_step or force
                if emit and pct is not None:
                    e["_bus_pct"] = pct
        if emit:
            self._mirror(e, kind="progress")
        return e

    def finish(self, key, message=None, level="SUCCESS", scope=None):
        """Close a progress line (it stays in the log, frozen) and optionally add a result line."""
        with self._lock:
            e = self._open.pop(key, None)
            if e is not None:
                e["pct"] = 100.0 if level == "SUCCESS" and e["pct"] is not None else e["pct"]
                self._rev += 1
                e["rev"] = self._rev
        if message:
            return self.log(level, message, scope or (e["scope"] if e else None))
        return e

    # ---- diagnostics (technical detail, not shown in the normal view) -----------------------------
    def diag(self, message, exc=None, detail=None):
        entry = {"ts": round(self.clock(), 3), "time": clock_text(self.clock()), "message": scrub(message)}
        if exc is not None:
            entry["exception"] = scrub("".join(traceback.format_exception(type(exc), exc, exc.__traceback__))[-4000:])
        if detail:
            entry["detail"] = scrub(str(detail))[-4000:]
        with self._lock:
            self._diag.append(entry)
            del self._diag[:-self.max_diag]
        return entry

    def diagnostics(self):
        with self._lock:
            return list(self._diag)

    # ---- reading, exporting, clearing --------------------------------------------------------------
    @property
    def rev(self):
        return self._rev

    def entries(self, after_rev=0, limit=2000):
        """Entries created or updated after `after_rev` (the app polls with the last rev it has seen)."""
        with self._lock:
            out = [self._public(e) for e in self._entries if e["rev"] > after_rev]
            return out[-limit:]

    @staticmethod
    def _public(e):
        return {k: v for k, v in e.items() if not k.startswith("_")}

    def line(self, e):
        rep = f" (x{e['repeat']})" if e.get("repeat", 1) > 1 else ""
        scope = f"[{e['scope']}] " if e.get("scope") else ""
        return f"[{e['time']}] {e['level']:<8} {scope}{e['message']}{rep}"

    def export_text(self, include_diagnostics=False):
        with self._lock:
            lines = [self.line(e) for e in self._entries]
            if include_diagnostics and self._diag:
                lines.append("")
                lines.append("--- diagnostics (technical) ---")
                for d in self._diag:
                    lines.append(f"[{d['time']}] {d['message']}")
                    for k in ("exception", "detail"):
                        if d.get(k):
                            lines.extend("    " + x for x in d[k].splitlines())
            return "\n".join(lines) + "\n"

    def clear(self):
        with self._lock:
            self._entries.clear()
            self._open.clear()
            self._status.clear()
            self._rev += 1
            self._cleared_rev = self._rev
            return self._rev

    @property
    def cleared_rev(self):
        return self._cleared_rev

    def latest_line(self):
        with self._lock:
            return self.line(self._entries[-1]) if self._entries else ""
