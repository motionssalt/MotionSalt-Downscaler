"""Keep-alive round K1: the executing cell's status line, loop-lag meter and the child-priority wiring."""
import json
import os
import subprocess
import sys
import time

import pytest

from msd import priority
from msd.keepalive import KeepAlive, status_html


# ---- priority helper -------------------------------------------------------------------------------
def test_low_priority_prefixes_and_child_runs_niced():
    cmd = priority.low_priority([sys.executable, "-c", "import os,sys;print(os.nice(0));sys.stdout.flush()"])
    assert cmd[-3:] [-1] and cmd[-1] .startswith("import os")
    out = subprocess.run(cmd, capture_output=True, text=True, timeout=20)
    assert out.returncode == 0, out.stderr
    base = os.nice(0)
    if priority._prefix(priority.NICE):
        assert int(out.stdout.strip()) == min(19, base + priority.NICE)


def test_prefix_is_probed_and_missing_tools_leave_the_command_unchanged(monkeypatch):
    monkeypatch.setattr(priority, "_cache", {})
    monkeypatch.setattr(priority.shutil, "which", lambda name, *a, **k: None)
    assert priority.low_priority(["echo", "x"]) == ["echo", "x"]


def test_a_refusing_helper_is_not_used(monkeypatch):
    monkeypatch.setattr(priority, "_cache", {})
    monkeypatch.setattr(priority, "_works", lambda argv: False)
    assert priority.low_priority(["echo", "x"]) == ["echo", "x"]


def test_disabled_by_environment(monkeypatch):
    monkeypatch.setenv("MSD_NO_PRIORITY", "1")
    assert priority.low_priority(["echo", "x"]) == ["echo", "x"]
    assert "OMP_NUM_THREADS" not in priority.child_env({})


def test_thread_caps_leave_one_core_and_respect_overrides():
    env = priority.child_env({"OMP_NUM_THREADS": "7"})
    assert env["OMP_NUM_THREADS"] == "7"
    assert env["MKL_NUM_THREADS"] == str(priority.thread_cap())
    assert priority.thread_cap() == max(1, priority.cpus() - 1)
    assert env["MALLOC_ARENA_MAX"] == "2"


def test_nice_of_reads_proc():
    assert priority.nice_of(os.getpid()) == os.nice(0)
    assert priority.nice_of(2 ** 22 + 12345) is None


# ---- the real production paths start children niced ------------------------------------------------
PROBE = ("import json,os,sys;sys.stdin.readline();"
         "print(json.dumps({'kind':'result','result':{'nice':os.nice(0),'omp':os.environ.get('OMP_NUM_THREADS')}}))")


def test_worker_children_are_niced_with_capped_threads():
    cmd = priority.low_priority([sys.executable, "-u", "-c", PROBE])
    proc = subprocess.run(cmd, input="go\n", capture_output=True, text=True, env=priority.child_env(), timeout=20)
    assert proc.returncode == 0, proc.stderr
    result = json.loads(proc.stdout.strip())["result"]
    if priority._prefix(priority.NICE):
        assert result["nice"] == min(19, os.nice(0) + priority.NICE)
    assert result["omp"] == str(priority.thread_cap())


def test_setup_commands_are_niced(ctx):
    ctx.setup.command([sys.executable, "-c", "import os;print('NICE', os.nice(0), os.environ.get('MKL_NUM_THREADS'))"])
    lines = [e["message"] for e in ctx.bus.since(0, 500) if "NICE" in e.get("message", "")]
    assert lines, "setup output was not logged"
    _, nice, threads = lines[-1].split()[-3:]
    if priority._prefix(priority.NICE):
        assert int(nice) == min(19, os.nice(0) + priority.NICE)
    assert threads == str(priority.thread_cap())


# ---- status line and lag meter ---------------------------------------------------------------------
class FakeClock:
    def __init__(self):
        self.t = 1000.0

    def __call__(self):
        return self.t


class Ctx:
    class activity:  # noqa: N801
        busy = False

        @classmethod
        def active(cls):
            return cls.busy


def test_status_line_updates_about_every_interval_and_stays_bounded():
    clock, shown = FakeClock(), []
    ka = KeepAlive(Ctx, shown.append, tunnel=lambda: {"alive": True, "provider": "Cloudflare HTTP/2"}, every=25, clock=clock)
    for _ in range(600):  # ten minutes of one-second passes
        clock.t += 1
        ka.tick(1.0)
    assert 23 <= len(shown) <= 25, len(shown)  # one at t=1 then every 25 s
    assert all(len(h) < 700 for h in shown)  # tiny, replaced in place by a display handle
    assert "idle" in shown[-1] and "tunnel ok (Cloudflare HTTP/2)" in shown[-1]
    assert "tab" not in shown[-1].lower()


def test_status_shows_working_when_busy_and_stopped_tunnel():
    clock, shown = FakeClock(), []
    Ctx.activity.busy = True
    try:
        ka = KeepAlive(Ctx, shown.append, tunnel=lambda: {"alive": False}, every=1, clock=clock)
        clock.t += 2
        ka.tick(1.0)
    finally:
        Ctx.activity.busy = False
    assert "working" in shown[-1] and "tunnel stopped" in shown[-1]


def test_lag_meter_reports_a_stalled_loop():
    clock, shown = FakeClock(), []
    ka = KeepAlive(Ctx, shown.append, every=1000, clock=clock)
    clock.t += 1
    ka.tick(1.0)
    clock.t += 4.5  # the loop pass came 3.5 s late
    ka.tick(1.0)
    assert ka.last_lag_ms == 3500 and ka.max_lag_ms == 3500
    clock.t += 1
    ka.tick(1.0)
    assert ka.last_lag_ms == 0 and ka.max_lag_ms == 3500


def test_display_errors_never_escape():
    def boom(html):
        raise RuntimeError("display broke")
    ka = KeepAlive(Ctx, boom, every=0)
    assert ka.tick(1.0) is False
    ka.stopped()  # also silent


def test_status_html_is_escaped():
    text = status_html(3725, False, True, "<b>x</b>", "updated 10:00:00 UTC", 12)
    assert "<b>x</b>" not in text and "up 1 h 02 min" in text


# ---- colab.run: the cell stays executing, shows a live line and ends it cleanly ------------------------
def test_run_keeps_cell_executing_and_updates_one_status_line(tmp_path, monkeypatch):
    import threading
    from msd import colab
    from msd.context import Context as RealContext
    from msd.tunnel import Tunnel
    cards, status, made = [], [], []
    monkeypatch.setattr(colab, "Context", lambda **kw: made.append(RealContext(token="tok" * 11, **kw)) or made[-1])

    def opener(port, **kw):
        return Tunnel(f"http://127.0.0.1:{port}", lambda: None, lambda: True, "fake", "Fake provider")

    worker = threading.Thread(target=lambda: colab.run(
        content_dir=str(tmp_path), log_dir=str(tmp_path), display_card=cards.append, display_status=status.append,
        opener=opener, ensure_binary=lambda *a, **k: ("/bin/true", "fake"), rv_url="",
        poll_every=0.02, status_every=0.1), daemon=True)
    worker.start()
    deadline = time.monotonic() + 15
    while len(status) < 4 and time.monotonic() < deadline:
        time.sleep(0.05)
    assert worker.is_alive(), "the cell must stay executing while the server runs"
    assert len(status) >= 4 and all("MotionSalt is running" in s for s in status)
    made[0].shutdown_cb()
    worker.join(30)
    assert not worker.is_alive()
    assert "Session stopped." in status[-1]
