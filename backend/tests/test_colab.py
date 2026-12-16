"""msd.colab.run: success, failure cards, redaction, passive live tunnel, binary fallback, re-run safety."""
import functools
from pathlib import Path
from types import SimpleNamespace
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.error import HTTPError
from urllib.request import urlopen
from msd import tunnel as tunnel_module
import os
import re
import signal
import subprocess
import threading
import time

import pytest
import requests

from msd import colab
from msd.connection import decode_code
from msd.context import Context
from msd.tunnel import Tunnel
from msd.tunnel_diag import Attempt, RATE_LIMITED, TunnelFailure

SECRET = "tok-SECRET-0123456789abcdef"


def state_of(card):
    return re.search(r'data-state="([^"]+)"', card).group(1)


class Harness:
    def __init__(self, monkeypatch, tmp_path):
        self.cards, self.closed, self.opened, self.contexts, self.hooks = [], [], [], [], []
        self.tmp = tmp_path

        def make_ctx(**kw):
            ctx = Context(token=SECRET, **kw)
            self.contexts.append(ctx)
            return ctx
        monkeypatch.setattr(colab, "Context", make_ctx)

    def tunnel(self, port, label="Fake provider", alive=lambda: True, name="t"):
        host = "127.0.0.1" if not self.opened else "localhost"  # a different address if reopened
        t = Tunnel(f"http://{host}:{port}", lambda: self.closed.append(name), alive, "fake", label)
        self.opened.append(t)
        return t

    def collect(self, card):
        self.cards.append(card)
        for hook in self.hooks:
            hook(card)

    def run(self, **kw):
        kw.setdefault("ensure_binary", lambda d, log=None: ("/fake/cloudflared", "cloudflared version fake"))
        kw.setdefault("probe", lambda: {"udp_egress": {"ok": True, "detail": "fake"}})
        return colab.run(content_dir=str(self.tmp), log_dir=str(self.tmp), display_card=self.collect, **kw)

    @property
    def states(self):
        return [state_of(c) for c in self.cards]


@pytest.fixture
def h(monkeypatch, tmp_path):
    return Harness(monkeypatch, tmp_path)


def test_success_shows_provider_and_a_working_code(h):
    seen = {}

    def opener(port, **kw):
        seen["kw"] = kw
        kw["on_status"]({"phase": "opening", "attempt": 1, "of": 8, "provider": "Fake provider"})
        return h.tunnel(port)

    answers = []

    def probe_server(card):  # the server only lives while run() is active
        if state_of(card) == "connected":
            code = decode_code(re.search(r'value="(MSD1\.[^"]+)"', card).group(1))
            r = requests.get(h.opened[0].url + "/api/v1/health", headers={"Authorization": "Bearer " + SECRET}, timeout=5)
            answers.append((code, r.json()["session_id"]))
    h.hooks.append(probe_server)
    h.run(wait=False, opener=opener)
    assert h.states == ["starting", "connecting", "connecting", "connected"]
    assert "Trying Fake provider (attempt 1 of 8)" in h.cards[2]
    assert "Connected through Fake provider" in h.cards[-1]
    assert seen["kw"]["binary"] == "/fake/cloudflared" and seen["kw"]["binary_error"] is None
    code, session = answers[0]
    assert code["token"] == SECRET and session == code["id"]
    assert h.closed == ["t"]  # closed on the way out


def test_failure_card_has_real_reason_steps_and_no_secrets(h):
    detail = f"failed to unmarshal quick Tunnel\nAuthorization: Bearer {SECRET}\nhttps://x.example/?token={SECRET}"
    attempts = [Attempt("cloudflared", "Cloudflare (HTTP/2)", RATE_LIMITED, detail, 4.2, False, 1),
                Attempt("pinggy", "Pinggy", "network_blocked", "Connection closed by 1.2.3.4 port 443", 3.0, False, 255)]
    plan = []

    def opener(port, **kw):
        plan.append(kw["binary"])
        raise TunnelFailure("No tunnel provider could be opened (rate_limited).", RATE_LIMITED, attempts, "x")

    h.run(opener=opener, boot={"ref": "main", "stages": [("Install", 3.0)], "gpu": "yes"})
    card = h.cards[-1]
    assert state_of(card) == "error"
    assert "Could not connect" in card and "Cloudflare refused to open a tunnel" in card
    assert "Likely reason" in card and "Copy diagnostics" in card and "Show details" in card
    assert "Wait about 10 minutes" in card and "Cloudflare (HTTP/2): rate limited" in card
    assert "UDP egress" in card  # probe report
    assert SECRET not in card and "MSD1." not in card
    assert "Traceback" not in card
    assert "Install 3.0s" in card and "result:" in card
    assert h.closed == []


def test_unexpected_error_becomes_a_card_not_a_traceback(h):
    def opener(port, **kw):
        raise ValueError(f"boom with {SECRET}")

    h.run(opener=opener)  # must not raise
    card = h.cards[-1]
    assert state_of(card) == "error" and "unexpected problem" in card
    assert SECRET not in card and "ValueError" in card


def test_ctrl_c_shows_stopped_card(h):
    def opener(port, **kw):
        raise KeyboardInterrupt

    h.run(opener=opener)
    assert h.states[-1] == "stopped"


def test_server_start_failure_is_a_card(h, monkeypatch):
    monkeypatch.setattr(colab, "start_server", lambda ctx: (_ for _ in ()).throw(RuntimeError("no port")))
    h.run(opener=lambda *a, **k: None)
    assert state_of(h.cards[-1]) == "error" and "local MotionSalt API did not start" in h.cards[-1]


def test_missing_binary_does_not_stop_the_other_providers(h):
    got = {}

    def ensure(d, log=None):
        raise TunnelFailure("Could not get a working cloudflared program.", "binary_invalid")

    def opener(port, **kw):
        got.update(kw)
        return h.tunnel(port, "Pinggy")

    h.run(wait=False, opener=opener, ensure_binary=ensure)
    assert got["binary"] is None and "cloudflared" in got["binary_error"]
    assert h.states[-1] == "connected"


def test_prefetched_binary_is_verified_before_use(h, monkeypatch, tmp_path):
    bad = tmp_path / "notbinary"
    bad.write_text("<html>")
    got = {}
    h.run(wait=False, binary=str(bad), opener=lambda port, **kw: got.update(kw) or h.tunnel(port))
    assert got["binary"] == "/fake/cloudflared"  # fell back to ensure_binary


def test_rerun_stops_processes_of_the_previous_run(h):
    from msd.tunnel import Registry
    old = subprocess.Popen(["sleep", "60"], start_new_session=True)
    Registry(h.tmp).add(old.pid, "sleep")
    try:
        h.run(wait=False, opener=lambda port, **kw: h.tunnel(port))
        old.wait(timeout=10)
        assert old.returncode is not None
    finally:
        if old.poll() is None:
            os.killpg(old.pid, signal.SIGKILL)


def test_events_are_logged_to_the_bus(h):
    h.run(wait=False, opener=lambda port, **kw: h.tunnel(port))
    events = h.contexts[0].bus.since(0)
    text = " ".join(str(e) for e in (events[0] if isinstance(events, tuple) else events))
    assert "Tunnel ready via Fake provider" in text
    assert SECRET not in text


def test_unwritable_content_dir_falls_back_to_a_temp_dir(h, monkeypatch):
    """Outside Colab (or on a read-only disk) /content cannot be created: the session must still start."""
    bad = "/proc/msd-no-such-dir/content"
    assert colab.usable_dir(bad) != bad
    used = []
    real_registry = colab.Registry
    monkeypatch.setattr(colab, "Registry", lambda directory: used.append(directory) or real_registry(directory))

    def opener(port, **kw):
        return h.tunnel(port)

    def on_card(card):
        if state_of(card) == "connected":
            code = decode_code(re.search(r'value="(MSD1\.[^"]+)"', card).group(1))
            requests.post(code["url"] + "/api/v1/shutdown", headers={"Authorization": "Bearer " + code["token"]}, timeout=5)
    h.hooks.append(on_card)
    colab.run(content_dir=bad, log_dir=bad + "/logs", display_card=h.collect, opener=opener,
              ensure_binary=lambda d, log=None: ("/fake/cloudflared", "cloudflared version fake"),
              probe=lambda: {"udp_egress": {"ok": True, "detail": "fake"}})
    assert "connected" in h.states and "error" not in h.states
    assert used and used[0] != bad


@pytest.fixture
def unhealthy_origin():
    class Handler(BaseHTTPRequestHandler):
        requests = 0

        def do_GET(self):
            assert self.path == "/api/v1/health"
            type(self).requests += 1
            if self.requests % 2:
                time.sleep(0.25)  # longer than the accelerated client timeout
                return
            self.send_response(503)
            self.end_headers()

        def log_message(self, *args):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Handler) as origin:
        thread = threading.Thread(target=origin.serve_forever, daemon=True)
        thread.start()
        try:
            yield f"http://127.0.0.1:{origin.server_port}/api/v1/health"
        finally:
            origin.shutdown()
            thread.join(5)


@pytest.mark.parametrize("scenario", ["ok", "dies"])
def test_live_session_never_intervenes_under_health_failures(h, monkeypatch, scenario, unhealthy_origin):
    """Accelerate the baseline 30s loopback timer through eight failures (four virtual minutes)."""
    live, shutdown, baseline, ready = (threading.Event() for _ in range(4))
    errors, checks, connection = [], [], []
    monkeypatch.setenv('FAKE_CF_PLAN', f'http2={scenario}')
    monkeypatch.setenv('FAKE_CF_LIFE', '0.5')
    fake = str(Path(__file__).with_name('fake_cloudflared.py'))

    def guard(name):
        # After pairing, the ONLY allowed action is a restart once the process has exited.
        exited = bool(connection) and not connection[-1][0].alive()
        restart_step = name in ('opener', 'open_tunnel', 'Popen', 'startup probe', 'close')
        if live.is_set() and not shutdown.is_set() and not (exited and restart_step):
            errors.append(name)
            raise AssertionError(name)

    def wrap(obj, name):
        original = getattr(obj, name)

        def checked(*args, **kwargs):
            guard(name)
            return original(*args, **kwargs)
        monkeypatch.setattr(obj, name, checked)

    for obj, name in [(colab, 'start_server'), (tunnel_module, 'open_tunnel'),
                      (tunnel_module, 'check_public'), (tunnel_module, '_get'),
                      (tunnel_module._Child, 'close'), (tunnel_module.Registry, 'kill_stale'),
                      (subprocess, 'Popen'), (os, 'kill'), (os, 'killpg')]:
        wrap(obj, name)

    def verify(url, **kwargs):
        guard('startup probe')
        return True, 'mock 401'

    def opener(port, **kw):
        guard('opener')
        kw.update(binary=fake, strategies=tunnel_module.default_chain(fake)[:1], verify=verify)
        t = tunnel_module.open_tunnel(port, **kw)
        connection.append((t, kw['registry']._read()[0]['pid'], t.url))
        return t

    def health(req, timeout):
        if not live.is_set() or not req.full_url.startswith('http://127.0.0.1:'):
            errors.append('unexpected health endpoint')
            raise AssertionError('unexpected health endpoint')
        try:
            return urlopen(unhealthy_origin, timeout=0.08)
        except HTTPError as exc:
            checks.append(exc.code)
            raise
        except TimeoutError:
            checks.append("timeout")
            raise
        finally:
            if len(checks) >= 8:
                baseline.set()

    class AcceleratedEvent(threading.Event):
        def wait(self, interval=None):
            return super().wait(0.03 if interval == 30 else interval)

    monkeypatch.setattr(colab, 'threading', SimpleNamespace(Event=AcceleratedEvent, Thread=threading.Thread))
    monkeypatch.setattr(colab.urllib.request, 'urlopen', health)

    def on_card(card):
        if state_of(card) == 'connected':
            live.set()
            ready.set()
    h.hooks.append(on_card)
    worker = threading.Thread(target=lambda: h.run(opener=opener, poll_every=0.01), daemon=True)
    worker.start()
    def warnings():
        return [e for e in h.contexts[0].bus.since(0) if 'tunnel process stopped' in e.get('message', '')]

    try:
        assert ready.wait(10) and baseline.wait(10)
        assert checks[:8].count(503) >= 2 and checks[:8].count("timeout") >= 2
        t, pid, url = connection[0]
        if scenario == 'dies':
            deadline = time.monotonic() + 10
            while h.states.count('connected') < 2 and time.monotonic() < deadline:
                time.sleep(0.02)
            assert warnings() and len(connection) >= 2 and h.states.count('connected') >= 2
        else:
            time.sleep(0.2)
            assert t.alive() and Path(f'/proc/{pid}').exists()
            assert warnings() == [] and len(connection) == 1 and h.states.count('connected') == 1
            code = decode_code(re.search(r'value="(MSD1\.[^"]+)"', h.cards[-1]).group(1))
            assert code['url'] == url
        assert worker.is_alive() and h.states[-1] == 'connected' and not errors
    finally:
        shutdown.set()
        if h.contexts:
            h.contexts[0].shutdown_cb()
        worker.join(10)
    assert not worker.is_alive() and not errors
    assert tunnel_module.Registry(h.tmp)._read() == []


def test_startup_clock_preserves_completed_rows_and_advances_only_running_row():
    from msd.colab import StepClock

    now = [100.0]
    clock = StepClock([('backend', 0.8), ('install', 3.1)], clock=lambda: now[0])
    now[0] = 100.5
    start = clock.card()
    assert 'Done · 3.1s' in start and 'Done · 0.8s' in start
    assert 'data-running-ms="500">0.5s' in start
    now[0] = 101.5
    clock.advance()
    now[0] = 103.5
    first = clock.card()
    now[0] = 105.5
    later = clock.card()
    for markup in (first, later):
        assert all(f'Done · {d}s' in markup for d in ('3.1', '0.8', '1.5'))
    assert 'data-running-ms="2000">2.0s' in first
    assert 'data-running-ms="4000">4.0s' in later
    # Old boot contracts without diagnostics must not give completed steps a made-up duration.
    missing = StepClock([], clock=lambda: now[0]).card()
    assert missing.count('<small>Done</small>') == 2


def test_checking_phase_updates_progress_card(h):
    def opener(port, **kw):
        kw["on_status"]({"phase": "opening", "attempt": 1, "of": 8, "provider": "Fake provider"})
        kw["on_status"]({"phase": "checking", "attempt": 1, "of": 8, "provider": "Fake provider"})
        return h.tunnel(port)
    h.run(wait=False, opener=opener)
    assert "Trying Fake provider (attempt 1 of 8)" in h.cards[2]
    assert "Verifying Fake provider connection (attempt 1 of 8)" in h.cards[3]
