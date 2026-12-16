import time

from msd.activity import (Activity, DEFAULT_INTERVAL, Heartbeat, evaluate_watchdog)
from msd.events import EventBus
from conftest import FakeProbes


def test_default_interval_is_within_five_seconds():
    assert 3.0 <= DEFAULT_INTERVAL <= 5.0


def test_heartbeat_gap_never_exceeds_5s_during_long_silent_task():
    """A fake long task that prints NOTHING: heartbeats alone must keep the log alive (<=5s gaps)."""
    bus, act, probes = EventBus("s"), Activity(), FakeProbes()
    hb = Heartbeat(bus, act, probes)  # default interval
    hb.start()
    try:
        act.begin("job", stage="pass1")
        time.sleep(10.5)
    finally:
        act.end("job")
        hb.stop()
    beats = [e for e in bus.since(0, 1000) if e["kind"] == "heartbeat"]
    assert len(beats) >= 3, beats
    ts = [e["ts"] for e in beats]
    gaps = [b - a for a, b in zip(ts, ts[1:])]
    assert max(gaps) <= 5.0, gaps
    d = beats[-1]["data"]
    for k in ("stage", "elapsed_s", "since_output_s", "worker_alive", "watchdog", "gpu", "cpu_pct",
              "ram_used_mb", "disk_free_gb"):
        assert k in d
    assert d["gpu"]["util"] == 50.0


def test_no_heartbeat_when_idle():
    bus, act = EventBus("s"), Activity()
    hb = Heartbeat(bus, act, FakeProbes(), interval=0.2)
    hb.start(); time.sleep(0.9); hb.stop()
    assert not [e for e in bus.since(0) if e["kind"] == "heartbeat"]


def test_watchdog_state_function():
    assert evaluate_watchdog(5, True, 0, 0) == "working"
    assert evaluate_watchdog(100, True, 87, 0) == "quiet"       # GPU busy
    assert evaluate_watchdog(100, True, 0, 60) == "quiet"       # worker CPU busy (ffmpeg)
    assert evaluate_watchdog(100, True, 0, 0) == "quiet"        # not long enough to call it stalled
    assert evaluate_watchdog(300, True, 0, 0) == "stalled"
    assert evaluate_watchdog(1, False, 90, 90) == "dead"


def test_watchdog_events_emitted_on_transitions():
    bus, act, probes = EventBus("s"), Activity(), FakeProbes()
    alive = {"v": True}
    hb = Heartbeat(bus, act, probes, interval=0.1, quiet_after=0.3, stall_after=0.9)
    act.begin("job", stage="x", alive_fn=lambda: alive["v"])
    hb.beat()
    assert hb.state == "working"
    time.sleep(0.45)
    hb.beat()
    assert hb.state == "quiet"          # no output but GPU at 50%
    probes.gpu_util = 0.0
    time.sleep(0.6)
    hb.beat()
    assert hb.state == "stalled"
    alive["v"] = False
    hb.beat()
    assert hb.state == "dead"
    states = [e["data"]["state"] for e in bus.since(0) if e["kind"] == "watchdog"]
    assert states == ["working", "quiet", "stalled", "dead"]


def test_health_reports_watchdog_and_gpu(client, ctx):
    h = client.get("/api/v1/health").json()
    assert h["api_version"] == "1.0.0" and h["min_app_version"] == "1.0.0"
    assert h["gpu"]["name"] == "Fake T4" and h["session_id"] == "sess1"
    for k in ("setup", "active_job", "queue_length", "disk_free_gb", "uptime_s", "last_seq", "activity_rev"):
        assert k in h


def test_slow_gpu_probe_does_not_block_heartbeat():
    import threading
    from msd.probes import Probes
    gate=threading.Event()
    began=threading.Event()
    def slow():
        began.set()
        gate.wait(3)
        return {'util':1}
    probes=Probes()
    probes.gpu=slow
    bus, activity=EventBus('s'), Activity()
    activity.begin('task')
    heartbeat=Heartbeat(bus,activity,probes,interval=.1)
    heartbeat.start()
    try:
        assert began.wait(1)
        deadline=time.monotonic()+1
        while len([e for e in bus.since(0) if e['kind']=='heartbeat'])<2 and time.monotonic()<deadline:
            time.sleep(.02)
        assert len([e for e in bus.since(0) if e['kind']=='heartbeat'])>=2
    finally:
        gate.set()
        heartbeat.stop()
        heartbeat.join(2)
