import re

from msd.dlog import ActivityLog, safe_url, scrub


class Clock:
    def __init__(self, t=1_000_000.0):
        self.t = t

    def __call__(self):
        return self.t


def mk(**kw):
    c = Clock()
    return ActivityLog(clock=c, **kw), c


def test_levels_timestamps_and_order():
    log, c = mk()
    log.info("Torrent added successfully.")
    c.t += 2
    log.info("Retrieving torrent metadata...")
    c.t += 5
    log.success("Metadata retrieved.")
    c.t += 1
    log.warning("Slow peers")
    c.t += 1
    log.error("Tracker unreachable")
    es = log.entries()
    assert [e["level"] for e in es] == ["INFO", "INFO", "SUCCESS", "WARNING", "ERROR"]
    assert [e["ts"] for e in es] == sorted(e["ts"] for e in es)
    assert re.fullmatch(r"\d\d:\d\d:\d\d", es[0]["time"])
    assert es[2]["ts"] - es[0]["ts"] == 7
    assert log.export_text().splitlines()[2].startswith("[") and "SUCCESS" in log.export_text().splitlines()[2]


def test_identical_consecutive_messages_collapse():
    log, _ = mk()
    for _ in range(50):
        log.info("Waiting for peers...")
    es = log.entries()
    assert len(es) == 1 and es[0]["repeat"] == 50
    assert "(x50)" in log.export_text()


def test_status_prints_only_on_change():
    log, _ = mk()
    for _ in range(10):
        log.status("t1", "Tracker: connecting")
    log.status("t1", "Tracker: connected")
    log.status("t1", "Tracker: connected")
    assert [e["message"] for e in log.entries()] == ["Tracker: connecting", "Tracker: connected"]


def test_progress_updates_in_place_and_is_throttled():
    log, c = mk(progress_min_pct=1.0, progress_min_interval=1.0)
    for i in range(0, 1001):  # 1000 ticks, 0.0% .. 100.0%
        c.t += 0.05
        log.progress("ep1", f"Episode_01.mkv - {i/10:.0f}%", pct=i / 10)
    log.finish("ep1", "Episode_01.mkv downloaded.")
    es = log.entries()
    prog = [e for e in es if e["level"] == "PROGRESS"]
    assert len(prog) == 1, "one line per file, not thousands"
    assert prog[0]["pct"] == 100.0
    assert es[-1]["level"] == "SUCCESS"
    assert len(es) == 2


def test_progress_rev_changes_so_apps_refetch_updates():
    log, c = mk()
    log.progress("a", "A 10%", pct=10)
    r1 = log.rev
    c.t += 3
    log.progress("a", "A 40%", pct=40)
    changed = log.entries(after_rev=r1)
    assert len(changed) == 1 and changed[0]["message"] == "A 40%"
    assert log.entries(after_rev=log.rev) == []


def test_bus_receives_throttled_progress_not_every_tick():
    class Bus:
        def __init__(self):
            self.events = []

        def emit(self, level, source, stage, message, data=None, kind="log", progress=None):
            self.events.append((level, kind, message))

    bus = Bus()
    log = ActivityLog(bus=bus, clock=Clock())
    c = log.clock
    for i in range(0, 101):
        c.t += 2
        log.progress("f", f"f {i}%", pct=i)
    assert 15 <= len(bus.events) <= 30


def test_secrets_never_logged():
    log, _ = mk()
    log.info("GET https://user:pw@example.com/a/b.mkv?token=abc123&sig=zzz Authorization: Bearer abcdefghijkl")
    log.info("Cookie: SID=secretvalue; HSID=other")
    log.info("pat github_pat_" + "FAKE0123456789abcdefghijklmnopqrstuvwxyz0123456789ABCDEFGHIJKLMNOP")
    log.error("failed", exc=RuntimeError("boom token=sekrit1234"))
    out = log.export_text(include_diagnostics=True)
    for bad in ("user:pw", "abc123", "zzz", "abcdefghijkl", "secretvalue", "github_pat_FAKE", "sekrit1234"):
        assert bad not in out, bad
    assert "https://example.com/a/b.mkv" in out


def test_error_keeps_traceback_out_of_normal_view():
    log, _ = mk()
    try:
        raise ValueError("raw python detail")
    except ValueError as e:
        log.error("Could not read the file list from the torrent.", exc=e)
    normal = log.export_text()
    assert "Traceback" not in normal and "raw python detail" not in normal
    assert "Could not read the file list" in normal
    assert "Traceback" in log.export_text(include_diagnostics=True)
    assert log.diagnostics() and "raw python detail" in log.diagnostics()[0]["exception"]


def test_clear_keeps_new_entries_and_bumps_rev():
    log, _ = mk()
    log.info("a")
    before = log.rev
    log.clear()
    assert log.entries() == [] and log.rev > before
    log.info("b")
    assert [e["message"] for e in log.entries()] == ["b"]


def test_safe_url_and_scrub():
    assert safe_url("https://h.example/p/q.mkv?x=1#f") == "https://h.example/p/q.mkv"
    assert scrub("see https://a.b/c?d=e now") == "see https://a.b/c now"


def test_max_entries_trims_oldest():
    log, _ = mk(max_entries=100)
    for i in range(300):
        log.info(f"line {i}")
    es = log.entries()
    assert len(es) == 100 and es[-1]["message"] == "line 299"
