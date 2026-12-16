import json
import threading

from msd.events import EventBus


def test_seq_monotonic_and_shape(tmp_path):
    b = EventBus("s", log_dir=str(tmp_path))
    evs = [b.emit("info", "setup", "weights", f"m{i}") for i in range(5)]
    assert [e["seq"] for e in evs] == [1, 2, 3, 4, 5]
    e = evs[0]
    for k in ("seq", "ts", "level", "source", "stage", "message", "kind"):
        assert k in e


def test_since_replays_exactly(tmp_path):
    b = EventBus("s", log_dir=str(tmp_path))
    for i in range(10):
        b.emit(message=str(i))
    got = b.since(4)
    assert [e["seq"] for e in got] == [5, 6, 7, 8, 9, 10]
    assert b.since(10) == []
    assert len(b.since(0, limit=3)) == 3


def test_ring_trim_and_file_fallback(tmp_path):
    b = EventBus("s", log_dir=str(tmp_path), ring_size=100)
    for i in range(300):
        b.emit(message=f"e{i}")
    assert len(b._buf) <= 125
    got = b.since(0, limit=1000)
    assert [e["seq"] for e in got] == list(range(1, 301))  # served from JSONL + ring, no gaps
    assert got[0]["message"] == "e0"


def test_jsonl_file_has_every_event(tmp_path):
    b = EventBus("sid", log_dir=str(tmp_path))
    for i in range(50):
        b.emit(message=str(i))
    b.flush()
    lines = open(b.path).read().splitlines()
    assert len(lines) == 50 and json.loads(lines[-1])["seq"] == 50


def test_thread_safety(tmp_path):
    b = EventBus("s", log_dir=str(tmp_path))
    def w():
        for _ in range(200):
            b.emit(message="x")
    ts = [threading.Thread(target=w) for _ in range(8)]
    [t.start() for t in ts]
    [t.join() for t in ts]
    seqs = [e["seq"] for e in b.since(0, 5000)]
    assert seqs == list(range(1, 1601))


def test_heartbeat_does_not_count_as_output(tmp_path):
    b = EventBus("s")
    before = b.last_output_ts
    import time; time.sleep(0.02)
    b.emit(kind="heartbeat")
    assert b.last_output_ts == before
    b.emit(kind="log")
    assert b.last_output_ts > before


def test_20000_ring_default(tmp_path):
    b = EventBus("s")
    assert b._ring >= 20000
