"""Tunnel hardening: classifier, redaction, binary integrity, strategy chain, re-run safety."""
import os
import signal
import subprocess
import sys
import time
from pathlib import Path

import pytest

from msd import tunnel as T
from msd import tunnel_bin as B
from msd import tunnel_diag as D

FAKE = str(Path(__file__).with_name("fake_cloudflared.py"))
OK = lambda url, timeout=0, alive=None: (True, "reachable via fake")  # noqa: E731
DEAD = lambda url, timeout=0, alive=None: (False, "no connection: name does not resolve yet")  # noqa: E731


def fast(rounds=1, total=60, **kw):
    return T.Timeouts(url=4, reach=2, total=total, backoff_base=1.0, backoff_cap=4.0, rounds=rounds, **kw)


def fake_ssh(key="ssh1", provider="pinggy"):
    return T.Strategy(key, provider, "Fake " + key, lambda port: [FAKE, "tunnel", "--protocol", key],
                      r"https://[a-z0-9-]+\.trycloudflare\.com\b", wait=4, stdin=True, reject_hosts=("api",))


def chain(extra=()):
    return T.default_chain(FAKE)[:2] + list(extra)


@pytest.fixture
def sleeps():
    return []


def run_chain(monkeypatch, plan, sleeps, strategies=None, verify=OK, **kw):
    monkeypatch.setenv("FAKE_CF_PLAN", plan)
    events = []
    t = T.open_tunnel(1234, binary=FAKE, strategies=strategies or chain(), timeouts=kw.pop("timeouts", fast()),
                      verify=verify, sleep=sleeps.append, on_status=events.append, have_ssh=True,
                      rng=lambda: 0.5, **kw)
    return t, events


# ---- classification (real cloudflared / ssh messages) ----------------------------------------

@pytest.mark.parametrize("text,kw,expected", [
    ("failed to unmarshal quick Tunnel: invalid character 'e' looking for beginning of value", {}, D.RATE_LIMITED),
    ("error code: 1015", {}, D.RATE_LIMITED),
    ("HTTP 429 Too Many Requests", {}, D.RATE_LIMITED),
    ('failed to request quick Tunnel: Post "https://api.trycloudflare.com/tunnel": dial tcp: lookup api.trycloudflare.com: no such host', {}, D.NETWORK_BLOCKED),
    ("read tcp 192.168.0.91:55871->172.16.16.16:443: wsarecv: An existing connection was forcibly closed", {}, D.NETWORK_BLOCKED),
    ("ssh: Could not resolve hostname localhost.run: Name or service not known", {}, D.NETWORK_BLOCKED),
    ("Connection closed by 54.161.197.247 port 443", {}, D.NETWORK_BLOCKED),
    ('ERR Failed to dial a quic connection error="timeout: no recent network activity"', {}, D.UDP_QUIC_BLOCKED),
    ("bash: ./cloudflared: cannot execute binary file: Exec format error", {}, D.BINARY_INVALID),
    ("ssh: not found", {}, D.BINARY_INVALID),
    ("INF Requesting new quick Tunnel", {"timed_out": True}, D.NO_URL_TIMEOUT),
    ("INF https://x.trycloudflare.com", {"announced": True, "probe_failed": True}, D.URL_UNREACHABLE),
    ('ERR failed to dial to edge with quic: timeout', {"announced": True, "probe_failed": True}, D.UDP_QUIC_BLOCKED),
    ("something odd", {}, D.UNKNOWN),
])
def test_classifier(text, kw, expected):
    assert D.classify(text, **kw) == expected


def test_all_required_kinds_exist():
    for k in ("rate_limited", "network_blocked", "udp_quic_blocked", "binary_invalid", "no_url_timeout",
              "url_unreachable", "unknown"):
        assert k in D.KINDS


def test_redactor_removes_token_code_and_bearer():
    r = D.Redactor(["SECRETTOKEN123"])
    out = r("Authorization: Bearer abcdefghijkl and SECRETTOKEN123 and MSD1.eyJ2IjoxfQ \x1b[31mred\x1b[0m")
    assert "SECRETTOKEN123" not in out and "abcdefghijkl" not in out and "eyJ2IjoxfQ" not in out
    assert "\x1b" not in out and "red" in out


# ---- chain order, fallback, backoff ---------------------------------------------------------

def test_default_chain_order_and_flags_and_no_ngrok():
    keys = [s.key for s in T.default_chain("/bin/cloudflared")]
    assert keys[:2] == ["cloudflared-http2", "cloudflared-quic"] and len(keys) >= 3
    http2, quic = T.default_chain("/bin/cloudflared")[:2]
    c1, c2 = http2.build(80), quic.build(80)
    assert c1[c1.index("--protocol") + 1] == "http2" and c1[c1.index("--edge-ip-version") + 1] == "4"
    assert c2[c2.index("--protocol") + 1] == "quic"
    assert all("127.0.0.1:80" in " ".join(s.build(80)) for s in T.default_chain("/bin/cloudflared"))
    src = Path(T.__file__).read_text().lower()
    assert "ngrok" not in src and "getpass" not in src


def test_success_first_try(monkeypatch, sleeps):
    t, events = run_chain(monkeypatch, "http2=ok", sleeps)
    try:
        assert t.url == "https://fake-tunnel-http2.trycloudflare.com" and t.alive()
        assert t.provider == "cloudflared" and "HTTP/2" in t.label and not t.attempts
        assert events[0]["phase"] == "opening" and events[0]["attempt"] == 1
    finally:
        t.close()
    assert not t.alive()


def test_rate_limit_skips_quic_and_falls_to_next_provider(monkeypatch, sleeps):
    t, _ = run_chain(monkeypatch, "http2=rate_limit,quic=ok,ssh1=ok", sleeps, strategies=chain([fake_ssh()]))
    try:
        assert t.provider == "pinggy" and t.url.endswith("fake-tunnel-ssh1.trycloudflare.com")
        kinds = [(a.label, a.kind) for a in t.attempts]
        assert kinds == [("Cloudflare (HTTP/2)", D.RATE_LIMITED)]  # quic was skipped, not tried
    finally:
        t.close()


def test_network_error_at_api_skips_second_cloudflared_protocol(monkeypatch, sleeps):
    t, _ = run_chain(monkeypatch, "http2=net_error,quic=ok,ssh1=ok", sleeps, strategies=chain([fake_ssh()]))
    try:
        assert t.provider == "pinggy" and [a.kind for a in t.attempts] == [D.NETWORK_BLOCKED]
    finally:
        t.close()


def test_quic_failure_does_not_skip_quic_step_order(monkeypatch, sleeps):
    t, _ = run_chain(monkeypatch, "http2=quic_fail,quic=ok", sleeps)
    try:
        assert "QUIC" in t.label and t.attempts[0].kind == D.UDP_QUIC_BLOCKED
    finally:
        t.close()


def test_exit_code_one_with_unknown_output_is_unknown(monkeypatch, sleeps):
    with pytest.raises(D.TunnelFailure) as err:
        run_chain(monkeypatch, "default=weird", sleeps, strategies=chain())
    assert {a.kind for a in err.value.attempts} == {D.UNKNOWN}


def test_no_url_until_timeout(monkeypatch, sleeps):
    started = time.monotonic()
    with pytest.raises(D.TunnelFailure) as err:
        run_chain(monkeypatch, "default=no_url", sleeps, strategies=chain()[:1], timeouts=fast())
    assert err.value.attempts[0].kind == D.NO_URL_TIMEOUT and time.monotonic() - started < 10


def test_url_announced_but_unreachable_moves_down_the_chain(monkeypatch, sleeps):
    def verify(url, timeout=0, alive=None):
        return (True, "ok") if "ssh1" in url else (False, "no connection: name does not resolve yet")
    t, _ = run_chain(monkeypatch, "http2=url_dead,quic=url_dead,ssh1=ok", sleeps, strategies=chain([fake_ssh()]),
                     verify=verify)
    try:
        assert t.provider == "pinggy"
        assert [a.kind for a in t.attempts] == [D.URL_UNREACHABLE, D.URL_UNREACHABLE]
        assert all(a.url_announced for a in t.attempts)
    finally:
        t.close()


def test_everything_fails_raises_with_all_attempts_and_no_leftover_processes(monkeypatch, sleeps, tmp_path):
    reg = T.Registry(tmp_path)
    with pytest.raises(D.TunnelFailure) as err:
        run_chain(monkeypatch, "default=url_dead", sleeps, strategies=chain([fake_ssh()]), verify=DEAD,
                  registry=reg)
    assert len(err.value.attempts) == 3 and err.value.kind == D.URL_UNREACHABLE
    assert reg._read() == []  # every child was stopped and forgotten


def test_binary_error_skips_cloudflared_but_still_tries_ssh(monkeypatch, sleeps):
    monkeypatch.setenv("FAKE_CF_PLAN", "ssh1=ok")
    t = T.open_tunnel(1, binary=None, binary_error="download was an HTML page", strategies=T.default_chain(None)[:2] + [fake_ssh()],
                      timeouts=fast(), verify=OK, sleep=sleeps.append, have_ssh=True)
    try:
        assert t.provider == "pinggy" and [a.kind for a in t.attempts] == [D.BINARY_INVALID] * 2
    finally:
        t.close()


def test_exec_format_error_is_binary_invalid(monkeypatch, sleeps):
    with pytest.raises(D.TunnelFailure) as err:
        run_chain(monkeypatch, "default=bad_format", sleeps, strategies=chain()[:1])
    assert err.value.attempts[0].kind == D.BINARY_INVALID


def test_missing_program_is_binary_invalid(sleeps):
    s = T.Strategy("x", "cloudflared", "X", lambda p: ["/nonexistent/cloudflared"], T._CF_URL, wait=2, binary="/nonexistent/cloudflared")
    with pytest.raises(D.TunnelFailure) as err:
        T.open_tunnel(1, strategies=[s], timeouts=fast(), verify=OK, sleep=sleeps.append)
    assert err.value.attempts[0].kind == D.BINARY_INVALID


def test_api_url_in_error_text_is_never_taken_as_the_tunnel(monkeypatch, sleeps):
    with pytest.raises(D.TunnelFailure) as err:
        run_chain(monkeypatch, "default=api_url_only", sleeps, strategies=chain()[:1])
    assert err.value.attempts[0].kind == D.NETWORK_BLOCKED and not err.value.attempts[0].url_announced


def test_backoff_pauses_are_bounded_jittered_and_grow(monkeypatch, sleeps):
    monkeypatch.setenv("FAKE_CF_PLAN", "default=weird")
    jit = iter([0.0, 1.0, 0.0, 1.0, 0.5, 0.5])  # jitter factor 0.75 .. 1.25
    with pytest.raises(D.TunnelFailure):
        T.open_tunnel(1, binary=FAKE, strategies=[T.default_chain(FAKE)[0], T.default_chain(FAKE)[1], fake_ssh()],
                      timeouts=fast(rounds=2, total=120), verify=OK, sleep=sleeps.append, have_ssh=True,
                      rng=lambda: next(jit))
    assert sleeps and all(0 < p <= 4.0 * 1.25 for p in sleeps)  # never above cap * max jitter
    assert sleeps[0] == pytest.approx(1.0 * 0.75) and sleeps[1] == pytest.approx(2.0 * 1.25)
    assert sleeps[2] == pytest.approx(4.0 * 0.75)  # the doubling is capped at 4


def test_total_deadline_stops_the_chain(monkeypatch):
    monkeypatch.setenv("FAKE_CF_PLAN", "default=no_url")
    started = time.monotonic()
    with pytest.raises(D.TunnelFailure):
        T.open_tunnel(1, binary=FAKE, strategies=chain([fake_ssh()]) * 3, verify=OK, sleep=lambda s: None,
                      timeouts=T.Timeouts(url=30, reach=2, total=3, rounds=3), have_ssh=True)
    assert time.monotonic() - started < 12


def test_diagnostics_never_contain_token_or_code(monkeypatch, sleeps):
    monkeypatch.setenv("FAKE_CF_SECRET", "SECRETTOKEN123")
    redact = D.Redactor(["SECRETTOKEN123"])
    t, _ = run_chain(monkeypatch, "http2=leaks", sleeps, redact=redact)
    try:
        time.sleep(0.4)
        shown = "\n".join(t.tail())
        assert "SECRETTOKEN123" not in shown and "eyJ2IjoxfQ" not in shown and "[redacted]" in shown
    finally:
        t.close()
    with pytest.raises(D.TunnelFailure) as err:
        run_chain(monkeypatch, "default=leaks", sleeps, strategies=chain()[:1], verify=DEAD, redact=redact)
    assert "SECRETTOKEN123" not in err.value.attempts[0].detail


# ---- binary integrity -----------------------------------------------------------------------

def elf(path, size=2_000_000):
    path.write_bytes(b"\x7fELF" + b"\0" * size)
    return path


def good_run(*a, **k):
    return subprocess.CompletedProcess(a, 0, stdout="cloudflared version 2026.3.0", stderr="")


def test_verify_rejects_html_small_and_non_version(tmp_path):
    html = tmp_path / "h"
    html.write_text("<!DOCTYPE html>" + "x" * 10)
    ok, why = B.verify_binary(html)
    assert not ok and "HTML" in why
    small = tmp_path / "s"
    small.write_bytes(b"\x7fELF" + b"\0" * 100)
    assert not B.verify_binary(small)[0]
    assert not B.verify_binary(tmp_path / "missing")[0]
    big = elf(tmp_path / "b")
    bad = lambda *a, **k: subprocess.CompletedProcess(a, 1, stdout="", stderr="nope")  # noqa: E731
    assert not B.verify_binary(big, run=bad)[0]
    assert B.verify_binary(big, run=good_run)[0]


def test_release_urls_try_latest_then_pinned_and_pick_arch():
    urls = B.release_urls("x86_64")
    assert urls[0].endswith("/latest/download/cloudflared-linux-amd64")
    assert f"/download/{B.PINNED_VERSION}/cloudflared-linux-amd64" in urls[1]
    assert B.release_urls("aarch64")[0].endswith("arm64")
    with pytest.raises(D.TunnelFailure):
        B.release_urls("riscv64")


def test_download_html_then_pinned_fallback_works(tmp_path):
    calls = []

    def fetch(url, dest, timeout):
        calls.append(url)
        Path(dest).write_bytes(b"<html>rate limited</html>" if "latest" in url else b"\x7fELF" + b"\0" * 2_000_000)
    path, _ = B.ensure_cloudflared(tmp_path, fetch=fetch, verify=lambda p: B.verify_binary(p, run=good_run),
                                   sleep=lambda s: None, machine="x86_64", which=lambda n: None, log=lambda *_: None)
    assert Path(path).is_file() and calls[0].endswith("latest/download/cloudflared-linux-amd64") and "2026.3.0" in calls[-1]
    assert len(calls) == 3  # latest twice (retry), then pinned


def test_cached_good_binary_is_reused_and_corrupt_cache_redownloaded(tmp_path):
    cache = tmp_path / (".msd-cloudflared-" + B.PINNED_VERSION)
    elf(cache)
    verify = lambda p: B.verify_binary(p, run=good_run)  # noqa: E731
    fetch = lambda *a: pytest.fail("must not download when the cache is good")  # noqa: E731
    path, _ = B.ensure_cloudflared(tmp_path, fetch=fetch, verify=verify, machine="x86_64", which=lambda n: None)
    assert path == str(cache)
    cache.write_bytes(b"<html>corrupt</html>")
    got = []
    def refetch(url, dest, timeout):
        got.append(url)
        Path(dest).write_bytes(b"\x7fELF" + b"\0" * 2_000_000)
    path, _ = B.ensure_cloudflared(tmp_path, fetch=refetch, verify=verify, machine="x86_64", which=lambda n: None,
                                   sleep=lambda s: None, log=lambda *_: None)
    assert got and B.verify_binary(path, run=good_run)[0]


def test_download_failure_kinds(tmp_path):
    def boom(url, dest, timeout):
        raise OSError("Network is unreachable")
    with pytest.raises(D.TunnelFailure) as err:
        B.ensure_cloudflared(tmp_path, fetch=boom, sleep=lambda s: None, machine="x86_64", which=lambda n: None,
                             log=lambda *_: None)
    assert err.value.kind == D.NETWORK_BLOCKED

    def html(url, dest, timeout):
        Path(dest).write_bytes(b"<html></html>")
    with pytest.raises(D.TunnelFailure) as err:
        B.ensure_cloudflared(tmp_path, fetch=html, sleep=lambda s: None, machine="x86_64", which=lambda n: None,
                             log=lambda *_: None)
    assert err.value.kind == D.BINARY_INVALID and "HTML" in str(err.value)


# ---- reachability proof ---------------------------------------------------------------------

UNAUTH = (401, '{"error":{"code":"unauthorized","message":"missing or wrong token"}}', "system")


def seq(*answers):
    it = iter(answers)

    def get(url, timeout):
        assert url.endswith("/api/v1/health")
        a = next(it)
        if isinstance(a, Exception):
            raise a
        return a
    return get


def fake_clock():
    now = [0.0]
    return (lambda: now[0]), (lambda s: now.__setitem__(0, now[0] + s))


def test_check_public_waits_through_dns_errors_then_accepts_our_401():
    clock, sleep = fake_clock()
    ok, why = T.check_public("https://x.trycloudflare.com", timeout=60, clock=clock, sleep=sleep,
                             get=seq(OSError("name does not resolve yet"), (530, "x", "s"), UNAUTH))
    assert ok and "reachable" in why


def test_check_public_rejects_interstitial_and_wrong_401():
    clock, sleep = fake_clock()
    page = (200, "<html>Click to continue</html>", "system")
    ok, why = T.check_public("https://x", timeout=10, clock=clock, sleep=sleep, get=lambda u, t: page)
    assert not ok and "not from MotionSalt" in why
    other = (401, "<html>login</html>", "system")
    assert not T.check_public("https://x", timeout=5, clock=clock, sleep=sleep, get=lambda u, t: other)[0]
    assert not T.is_our_401(403, '{"error":{"code":"unauthorized"}}')


def test_check_public_is_time_bounded_and_stops_when_process_dies():
    clock, sleep = fake_clock()
    def never(u, t):
        raise OSError("name does not resolve yet")
    ok, _ = T.check_public("https://x", timeout=60, clock=clock, sleep=sleep, get=never)
    assert not ok and clock() <= 61
    clock2, sleep2 = fake_clock()
    ok, _ = T.check_public("https://x", timeout=60, clock=clock2, sleep=sleep2, get=never, alive=lambda: False)
    assert not ok and clock2() == 0


# ---- re-run safety --------------------------------------------------------------------------

def alive(pid):
    try:
        os.kill(pid, 0)
        return Path(f"/proc/{pid}/stat").read_text().split()[2] != "Z"
    except (OSError, ProcessLookupError):
        return False


def test_registry_kills_stale_children_but_not_unrelated_processes(tmp_path):
    ours = subprocess.Popen(["sleep", "60"], start_new_session=True)
    other = subprocess.Popen(["sleep", "61"], start_new_session=True)
    reg = T.Registry(tmp_path)
    reg.add(ours.pid, "sleep")
    reg.add(other.pid, "definitely-not-in-cmdline")  # simulates a reused PID
    try:
        assert reg.kill_stale() == 1
        ours.wait(timeout=5)
        assert not alive(ours.pid) and alive(other.pid)
        assert reg._read() == []
    finally:
        other.kill()
        other.wait()


def test_kill_leftovers_with_corrupt_or_missing_registry(tmp_path):
    assert T.kill_leftovers(tmp_path) == 0
    (tmp_path / ".msd-tunnel-procs.json").write_text("{not json")
    assert T.kill_leftovers(tmp_path) == 0


def test_closing_a_tunnel_leaves_no_process_group(monkeypatch, sleeps, tmp_path):
    reg = T.Registry(tmp_path)
    t, _ = run_chain(monkeypatch, "http2=ok", sleeps, registry=reg)
    pid = reg._read()[0]["pid"]
    assert alive(pid)
    t.close()
    time.sleep(0.2)
    assert not alive(pid) and reg._read() == []


def test_registry_rereads_a_command_line_that_is_briefly_empty(tmp_path, monkeypatch):
    """Regression: /proc/<pid>/cmdline can read empty right after start; the process must still be stopped."""
    proc = subprocess.Popen(["sleep", "60"], start_new_session=True)
    real = T._cmdline
    reads = {"n": 0}

    def flaky(pid):
        reads["n"] += 1
        return "" if reads["n"] <= 2 else real(pid)

    monkeypatch.setattr(T, "_cmdline", flaky)
    try:
        reg = T.Registry(tmp_path)
        reg.add(proc.pid, "sleep")
        assert reg.kill_stale() == 1
        proc.wait(timeout=10)
    finally:
        if proc.poll() is None:
            proc.kill()


def test_quic_hang_after_url_aborts_immediately_and_falls_back(monkeypatch, sleeps):
    # Real cloudflared announces a URL even when UDP/7844 is blocked, then loops retrying QUIC;
    # check_public must abort as soon as the QUIC failure is logged instead of waiting full reach timeout.
    def verify(url, timeout=0, alive=lambda: True):
        if "ssh1" in url:
            return True, "ok"
        end = time.monotonic() + timeout
        while time.monotonic() < end and alive():
            time.sleep(0.05)
        return False, "aborted" if not alive() else "timeout"

    t0 = time.monotonic()
    t2, _ = run_chain(
        monkeypatch, "http2=quic_fail,quic=quic_hang,ssh1=ok", sleeps,
        strategies=chain([fake_ssh()]),
        timeouts=T.Timeouts(url=10, reach=30, total=60, backoff_base=0.1, backoff_cap=0.2, rounds=1),
        verify=verify,
    )
    try:
        assert t2.provider == "pinggy"
        assert time.monotonic() - t0 < 5.0
        assert t2.attempts[1].kind == D.UDP_QUIC_BLOCKED
    finally:
        t2.close()
