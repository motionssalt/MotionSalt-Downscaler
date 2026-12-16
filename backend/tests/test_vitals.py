"""Keep-alive round K2: one-second vitals are tiny, bounded, redacted, cheap and never touch the replay ring."""
import json
import time

import pytest
from fastapi.testclient import TestClient

from msd.context import Context
from msd.events import VITALS_KEEP, EventBus
from msd.server import create_app
from msd.vitals import MAX_BYTES, VitalsSampler

from conftest import FakeProbes


def make_ctx(tmp_path, **kw):
    return Context(token="t" * 32, session_id="sessv", log_dir=str(tmp_path / "logs"),
                   content_dir=str(tmp_path), probes=FakeProbes(), start_heartbeat=False, **kw)


def test_frame_shape_and_size(tmp_path):
    c = make_ctx(tmp_path)
    try:
        s = VitalsSampler(c)
        s.tunnel = lambda: {"alive": True, "restarts": 2, "provider": "cloudflared"}
        d = s.sample()
        for k in ("t", "up", "busy", "ram", "disk", "load", "cf"):
            assert k in d
        assert d["ram"] == [2000, 12000] and d["cf"] == [1, 2] and d["busy"] == 0
        assert len(json.dumps(d, separators=(",", ":"))) < 400
    finally:
        c.close()


def test_vitals_do_not_use_the_replay_ring_or_the_file(tmp_path):
    c = make_ctx(tmp_path)
    try:
        c.bus.info("system", "x", "one real line")
        seq = c.bus.last_seq
        s = VitalsSampler(c)
        for _ in range(500):
            s.tick()
        assert c.bus.last_seq == seq                    # no seq consumed
        assert len(c.bus._buf) == seq                   # ring untouched
        assert len(c.bus._vitals) == VITALS_KEEP        # tiny separate buffer, bounded
        assert c.bus.last_vseq == 500
        c.bus.flush()
        assert open(c.bus.path).read().count("\n") == seq   # JSONL untouched
    finally:
        c.close()


def test_since_and_latest(tmp_path):
    b = EventBus("s", log_dir=None)
    for i in range(5):
        b.emit_vitals({"i": i})
    assert [v["d"]["i"] for v in b.vitals_since(None)] == [4]
    assert [v["vseq"] for v in b.vitals_since(2)] == [3, 4, 5]
    assert b.vitals_since(5) == []
    assert "seq" not in b.vitals_since(None)[0]         # old apps ignore frames without `seq`


def test_job_log_and_exception_fields_and_redaction(tmp_path):
    c = make_ctx(tmp_path)
    try:
        s = VitalsSampler(c, redact=lambda t: t.replace("SECRETWORD", "***"))
        c.bus.info("engine", "pass1", "frame 3 at https://abc-def.trycloudflare.com/x with /content/secret/dir/file.mkv")
        c.bus.error("engine", "job", "boom SECRETWORD")
        d = s.sample()
        blob = json.dumps(d)
        assert "trycloudflare" not in blob and "/content/secret" not in blob and "SECRETWORD" not in blob
        assert d["exc"].startswith("boom") and 1 <= len(d["log"]) <= 3
        again = s.sample()                               # nothing new logged: no repeated log field
        assert "log" not in again and again["exc"] == d["exc"]
    finally:
        c.close()


def test_frame_is_capped(tmp_path):
    c = make_ctx(tmp_path)
    try:
        s = VitalsSampler(c)
        for i in range(10):
            c.bus.error("engine", "job", "x" * 400)
        d = s.sample()
        assert len(json.dumps(d, separators=(",", ":"))) <= MAX_BYTES
    finally:
        c.close()


def test_sampler_is_cheap(tmp_path):
    c = make_ctx(tmp_path)
    try:
        s = VitalsSampler(c)
        s.tick()
        t0 = time.perf_counter()
        for _ in range(300):
            s.tick()
        per = (time.perf_counter() - t0) / 300
        assert per < 0.005, f"{per * 1000:.2f} ms per sample"
    finally:
        c.close()


def test_a_failing_probe_never_stops_the_sampler(tmp_path):
    c = make_ctx(tmp_path)
    try:
        c.probes.ram = lambda: (_ for _ in ()).throw(RuntimeError("x"))
        s = VitalsSampler(c)
        s.tick()
        assert s.samples == 1 and s.last["ram"] == [0, 0]
    finally:
        c.close()


def test_thread_runs_about_once_per_second_and_stops(tmp_path):
    c = make_ctx(tmp_path)
    try:
        s = VitalsSampler(c, interval=0.05)
        s.start()
        time.sleep(0.6)
        s.stop()
        n = s.samples
        assert 6 <= n <= 14, n
        time.sleep(0.2)
        assert s.samples == n
    finally:
        c.close()


def test_websocket_streams_vitals_and_old_clients_can_ignore_them(tmp_path):
    c = make_ctx(tmp_path)
    try:
        s = VitalsSampler(c)
        client = TestClient(create_app(c))
        with client.websocket_connect("/api/v1/stream?token=" + c.token) as ws:
            assert ws.receive_json()["kind"] == "hello"
            s.tick()
            frame = ws.receive_json()
            assert frame["kind"] == "vitals" and frame["vseq"] == 1 and "seq" not in frame
            c.bus.info("system", "x", "real")
            got = ws.receive_json()
            assert got["seq"] >= 1 and got["kind"] == "log"
    finally:
        c.close()


def test_logs_endpoint_returns_vitals_only_when_asked(tmp_path):
    c = make_ctx(tmp_path)
    try:
        s = VitalsSampler(c)
        for _ in range(3):
            s.tick()
        client = TestClient(create_app(c))
        h = {"Authorization": "Bearer " + c.token}
        plain = client.get("/api/v1/logs?after=0", headers=h).json()
        assert "vitals" not in plain
        withv = client.get("/api/v1/logs?after=0&vafter=1", headers=h).json()
        assert [v["vseq"] for v in withv["vitals"]] == [2, 3] and withv["last_vseq"] == 3
    finally:
        c.close()
