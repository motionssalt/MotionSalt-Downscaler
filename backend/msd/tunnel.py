"""Account-free tunnel strategy chain, startup reachability proof.

Order (no user choice): cloudflared http2 (IPv4), cloudflared quic, then SSH based services.
Each attempt has bounded waits; each announced address must answer ``GET /api/v1/health`` with
HTTP 401 (our auth) before it counts as connected. Output of child programs is captured, bounded
and redacted; the session token and connection code never reach diagnostics.
"""
import http.client
import json
import os
import queue
import random
import re
import shutil
import signal
import socket
import ssl
import struct
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from collections import deque
from pathlib import Path

from .tunnel_diag import (BINARY_INVALID, NETWORK_BLOCKED, RATE_LIMITED, UDP_QUIC_BLOCKED, UNKNOWN,
                          URL_UNREACHABLE, NO_URL_TIMEOUT, Attempt, Redactor, RingBuffer, TunnelFailure,
                          _QUIC, _RATE, classify)

_ANSI = re.compile(r"\x1b\[[0-9;?]*[ -/]*[@-~]|\x1b\][^\x07]*\x07")
_UA = "MotionSalt-Colab/2 (reachability)"


class Timeouts:
    """All waits in one place so tests can shrink them."""

    def __init__(self, url=15, reach=20, total=160, backoff_base=1.0, backoff_cap=6.0, rounds=2):
        self.url, self.reach, self.total = url, reach, total
        self.backoff_base, self.backoff_cap, self.rounds = backoff_base, backoff_cap, rounds


class Tunnel:
    """A running public address for the local server."""

    def __init__(self, url, close, alive=lambda: True, provider="", label="", tail=lambda: [], attempts=()):
        self.url, self.close, self.alive = url, close, alive
        self.provider, self.label, self.tail = provider, label, tail
        self.attempts = list(attempts)
        self.live_tail = tail
        self.exit_code = lambda: None


class Strategy:
    def __init__(self, key, provider, label, build, url_re, wait=15, stdin=False, reject_hosts=("api",),
                 binary=None):
        self.key, self.provider, self.label, self.build = key, provider, label, build
        self.url_re, self.wait, self.stdin, self.binary = re.compile(url_re), wait, stdin, binary
        self.reject_hosts = reject_hosts

    def accept(self, url):
        host = urllib.parse.urlsplit(url).hostname or ""
        return bool(host) and host.split(".")[0] not in self.reject_hosts


_SSH_OPTS = ["-T", "-o", "StrictHostKeyChecking=no", "-o", "UserKnownHostsFile=/dev/null",
             "-o", "ServerAliveInterval=30", "-o", "ServerAliveCountMax=3", "-o", "ExitOnForwardFailure=yes",
             "-o", "ConnectTimeout=10", "-o", "BatchMode=yes"]
_CF_URL = r"https://[a-z0-9-]+\.trycloudflare\.com\b"


def _cloudflared(binary, protocol, ipv4):
    def build(port):
        cmd = [binary, "tunnel", "--url", f"http://127.0.0.1:{port}", "--no-autoupdate", "--protocol", protocol]
        if ipv4:
            cmd += ["--edge-ip-version", "4"]
        return cmd
    return build


def default_chain(binary):
    """The automatic provider order. `binary` may be None (cloudflared is then unavailable)."""
    return [
        Strategy("cloudflared-http2", "cloudflared", "Cloudflare (HTTP/2)",
                 _cloudflared(binary, "http2", True), _CF_URL, wait=15, binary=binary or ""),
        Strategy("cloudflared-quic", "cloudflared", "Cloudflare (QUIC)",
                 _cloudflared(binary, "quic", False), _CF_URL, wait=15, binary=binary or ""),
        Strategy("pinggy", "pinggy", "Pinggy",
                 lambda port: ["ssh", *_SSH_OPTS, "-p", "443", f"-R0:127.0.0.1:{port}", "free@a.pinggy.io"],
                 r"https://[a-z0-9-]+\.(?:run\.pinggy-free\.link|free\.pinggy\.net)\b", wait=15,
                 stdin=True, reject_hosts=()),
        Strategy("localhost.run", "localhost.run", "localhost.run",
                 lambda port: ["ssh", *_SSH_OPTS, "-R", f"80:127.0.0.1:{port}", "nokey@localhost.run"],
                 r"https://[a-z0-9]+(?:\.[a-z0-9-]+)*\.lhr\.life\b", wait=15, stdin=True, reject_hosts=()),
    ]


def optional_strategies():
    """Providers that are verified by the smoke test but only used if listed in default_chain."""
    return [Strategy("serveo", "serveo", "Serveo",
                     lambda port: ["ssh", *_SSH_OPTS, "-R", f"80:127.0.0.1:{port}", "serveo.net"],
                     r"https://[a-z0-9-]+\.serveousercontent\.com\b", wait=15, stdin=True, reject_hosts=())]


# --- process registry: never leave zombies across cell re-runs ----------------------------------

def _cmdline(pid):
    try:
        return Path(f"/proc/{pid}/cmdline").read_bytes().replace(b"\0", b" ").decode("utf-8", "replace")
    except OSError:
        return ""


def _cmdline_settled(pid, tries=5, gap=0.03):
    """Like _cmdline, but a live process whose command line reads empty for a moment is re-read.

    Right after a process starts (or while it is exiting) /proc/<pid>/cmdline can briefly be empty;
    skipping such a process would leave it running forever (observed in ~5% of rapid test runs).
    """
    for n in range(tries):
        line = _cmdline(pid)
        if line or not Path(f"/proc/{pid}").exists():
            return line
        if n + 1 < tries:
            time.sleep(gap)
    return ""


class Registry:
    """Remembers tunnel child processes in a small file so a re-run can stop old ones."""

    def __init__(self, state_dir):
        self.path = Path(state_dir) / ".msd-tunnel-procs.json"
        self.lock = threading.Lock()

    def _read(self):
        try:
            data = json.loads(self.path.read_text())
            return [x for x in data if isinstance(x, dict) and isinstance(x.get("pid"), int)]
        except (OSError, ValueError):
            return []

    def _write(self, items):
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            self.path.write_text(json.dumps(items))
        except OSError:
            pass

    def add(self, pid, marker):
        with self.lock:
            self._write([x for x in self._read() if x["pid"] != pid] + [{"pid": pid, "marker": marker}])

    def remove(self, pid):
        with self.lock:
            self._write([x for x in self._read() if x["pid"] != pid])

    def kill_stale(self, log=lambda *_: None):
        """Kill recorded processes that are still ours (the cmdline check protects against PID reuse)."""
        killed = 0
        with self.lock:
            items = self._read()
            self._write([])
        for item in items:
            pid = item["pid"]
            line = _cmdline_settled(pid)
            if line and item.get("marker", "?") in line:
                _kill_group(pid)
                killed += 1
                log(f"Stopped an old tunnel process (pid {pid}).")
        return killed


def _kill_group(pid, grace=3.0):
    try:
        os.killpg(pid, signal.SIGTERM)
    except OSError:
        try:
            os.kill(pid, signal.SIGTERM)
        except OSError:
            return
    end = time.monotonic() + grace
    while time.monotonic() < end:
        if not _cmdline(pid):
            return
        time.sleep(0.1)
    for fn in (lambda: os.killpg(pid, signal.SIGKILL), lambda: os.kill(pid, signal.SIGKILL)):
        try:
            fn()
            return
        except OSError:
            continue


def kill_leftovers(state_dir, log=lambda *_: None):
    return Registry(state_dir).kill_stale(log)


# --- a running child ------------------------------------------------------------------------

class _Child:
    def __init__(self, strategy, port, redact, registry):
        self.strategy, self.registry = strategy, registry
        self.ring = RingBuffer(redact)
        self.live = deque(maxlen=20)  # output after verification, for diagnostics only
        self.redact = redact
        self.urls = queue.Queue(maxsize=1)
        self.verified = threading.Event()
        self.fatal = threading.Event()
        cmd = strategy.build(port)
        self.proc = subprocess.Popen(
            cmd, stdin=subprocess.PIPE if strategy.stdin else subprocess.DEVNULL,
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, start_new_session=True)
        self.pid = self.proc.pid
        if registry:
            registry.add(self.pid, os.path.basename(cmd[0]))
        threading.Thread(target=self._drain, daemon=True, name="msd-tunnel-drain").start()

    def _drain(self):
        try:
            for raw in iter(self.proc.stdout.readline, b""):
                if self.verified.is_set():
                    # keep the last lines for the black box; no URL parsing or updates
                    self.live.append(self.redact(_ANSI.sub("", raw[:400].decode("utf-8", "replace")).rstrip()))
                    continue
                line = _ANSI.sub("", raw.decode("utf-8", "replace")).rstrip()
                self.ring.add(line)
                if _RATE.search(line) or ("quic" in self.strategy.key and _QUIC.search(line)):
                    self.fatal.set()
                if self.urls.empty():
                    for m in self.strategy.url_re.finditer(line):
                        if self.strategy.accept(m.group(0)):
                            self.urls.put_nowait(m.group(0))
                            break
        except (OSError, ValueError):
            pass

    def alive(self):
        return self.proc.poll() is None

    def close(self):
        if self.proc.poll() is None:
            try:
                os.killpg(self.proc.pid, signal.SIGTERM)
            except OSError:
                self.proc.terminate()
            try:
                self.proc.wait(timeout=3)
            except subprocess.TimeoutExpired:
                try:
                    os.killpg(self.proc.pid, signal.SIGKILL)
                except OSError:
                    self.proc.kill()
                self.proc.wait()
        for stream in (self.proc.stdin, self.proc.stdout):
            try:
                if stream:
                    stream.close()
            except OSError:
                pass
        if self.registry:
            self.registry.remove(self.pid)


# --- reachability proof ---------------------------------------------------------------------

def _public_dns(host, timeout=3):
    """A records via 1.1.1.1 / 8.8.8.8 (UDP), independent of the local resolver and its caches."""
    qname = b"".join(bytes([len(p)]) + p.encode("ascii") for p in host.split("."))
    query = struct.pack(">HHHHHH", 0x4d53, 0x0100, 1, 0, 0, 0) + qname + b"\x00\x00\x01\x00\x01"
    for server in ("1.1.1.1", "8.8.8.8"):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(timeout)
        try:
            s.sendto(query, (server, 53))
            data, _ = s.recvfrom(1024)
        except OSError:
            continue
        finally:
            s.close()
        if len(data) < 12 or data[:2] != query[:2] or data[3] & 15 != 0:
            continue
        pos, ips = 12, []
        try:
            for _ in range(struct.unpack(">H", data[4:6])[0]):  # skip the question section
                while data[pos]:
                    pos += data[pos] + 1
                pos += 5
            for _ in range(struct.unpack(">H", data[6:8])[0]):
                if data[pos] & 0xC0 == 0xC0:
                    pos += 2
                else:
                    while data[pos]:
                        pos += data[pos] + 1
                    pos += 1
                rtype, _cls, _ttl, rdlen = struct.unpack(">HHIH", data[pos:pos + 10])
                pos += 10
                if rtype == 1 and rdlen == 4:
                    ips.append(socket.inet_ntoa(data[pos:pos + 4]))
                pos += rdlen
        except (IndexError, struct.error):
            continue
        if ips:
            return ips
    return []


def _get(url, timeout, headers=None):
    """GET `url` (no credentials unless `headers` has them). Returns (status, body_text, route). Raises OSError.

    Route "system" uses the normal resolver. If the name does not resolve (new quick-tunnel names are
    often not visible yet or negatively cached) a second route resolves through public DNS and connects
    to the IP directly with the right SNI and Host header.
    """
    parts = urllib.parse.urlsplit(url)
    path = (parts.path or "/") + ("?" + parts.query if parts.query else "")
    hdrs = {"User-Agent": _UA, "Accept": "application/json", **(headers or {})}
    req = urllib.request.Request(url, headers=hdrs)
    try:
        with urllib.request.urlopen(req, timeout=timeout, context=ssl.create_default_context()) as r:
            return r.status, r.read(4096).decode("utf-8", "replace"), "system"
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read(4096).decode("utf-8", "replace"), "system"
    except (urllib.error.URLError, OSError) as exc:
        reason = getattr(exc, "reason", exc)
        if not isinstance(reason, socket.gaierror):
            raise OSError(str(reason)) from exc
    ips = _public_dns(parts.hostname)
    if not ips:
        raise OSError("name does not resolve yet")
    sock = socket.create_connection((ips[0], parts.port or 443), timeout=timeout)
    try:
        tls = ssl.create_default_context().wrap_socket(sock, server_hostname=parts.hostname)
        conn = http.client.HTTPSConnection(parts.hostname, timeout=timeout)
        conn.sock = tls
        conn.request("GET", path, headers={"Host": parts.hostname, **hdrs})
        resp = conn.getresponse()
        body = resp.read(4096).decode("utf-8", "replace")
        conn.close()
        return resp.status, body, "public-dns"
    except Exception:
        sock.close()
        raise


def is_our_401(status, body):
    """The server's own auth answer: HTTP 401 with JSON {"error": {"code": "unauthorized"}}."""
    if status != 401:
        return False
    try:
        return json.loads(body).get("error", {}).get("code") == "unauthorized"
    except (ValueError, AttributeError):
        return False


def check_public(url, *, timeout=60, alive=lambda: True, sleep=time.sleep, clock=time.monotonic,
                 get=_get, request_timeout=8):
    """Poll `<url>/api/v1/health` (no token) until our 401 arrives. Returns (ok, detail)."""
    end = clock() + timeout
    delay, last = 1.0, "no answer yet"
    while True:
        try:
            status, body, route = get(url.rstrip("/") + "/api/v1/health", request_timeout)
            if is_our_401(status, body):
                return True, f"reachable via {route}"
            last = f"HTTP {status} from the address, but not from MotionSalt"
            if status in (502, 503, 504, 530):
                last = f"HTTP {status} (the tunnel is not connected to the server yet)"
        except OSError as exc:
            last = "no connection: " + str(exc)[:100]
        except Exception as exc:  # noqa: BLE001
            last = type(exc).__name__ + ": " + str(exc)[:100]
        if clock() + delay >= end or not alive():
            return False, last
        sleep(delay)
        delay = min(delay + 1, 4)


# --- strategy chain -------------------------------------------------------------------------

class _AttemptFailed(Exception):
    def __init__(self, attempt):
        super().__init__(attempt.kind)
        self.attempt = attempt


def _attempt(strategy, port, *, redact, registry, timeouts, verify, clock, on_status, deadline, attempt_no=1, total_attempts=1):
    t0 = clock()
    try:
        child = _Child(strategy, port, redact, registry)
    except OSError as exc:  # the program could not even be started
        raise _AttemptFailed(Attempt(strategy.provider, strategy.label, BINARY_INVALID,
                                     redact(f"{strategy.provider}: {exc}"), clock() - t0))
    try:
        url = None
        wait_end = min(clock() + min(strategy.wait, timeouts.url), deadline)
        while clock() < wait_end:
            try:
                url = child.urls.get(timeout=0.2)
                break
            except queue.Empty:
                if not child.alive() or child.fatal.is_set():
                    time.sleep(0.15)  # let the reader take the last lines
                    break
        if url is None and not child.urls.empty():
            url = child.urls.get_nowait()
        if url is None:
            code = child.proc.poll()
            text = child.ring.text(12) or "(no output)"
            kind = classify(text, exit_code=code, timed_out=code is None)
            raise _AttemptFailed(Attempt(strategy.provider, strategy.label, kind, text, clock() - t0,
                                         False, code))
        on_status({"phase": "checking", "provider": strategy.label, "attempt": attempt_no, "of": total_attempts})
        ok, why = verify(url, timeout=max(3, min(timeouts.reach, deadline - clock())), alive=lambda: child.alive() and not child.fatal.is_set())
        if not ok:
            code = child.proc.poll()
            text = (child.ring.text(12) + "\ncheck: " + why).strip()
            kind = classify(text, exit_code=code, announced=True, probe_failed=True)
            raise _AttemptFailed(Attempt(strategy.provider, strategy.label, kind, text, clock() - t0,
                                         True, code))
        owner = child
        owner.verified.set()
        tunnel = Tunnel(url, owner.close, owner.alive, strategy.provider, strategy.label,
                        lambda: owner.ring.tail(12))
        tunnel.live_tail = lambda: list(owner.live) or owner.ring.tail(20)
        tunnel.exit_code = owner.proc.poll
        child = None  # ownership moves to the Tunnel (the finally block must not close it)
        return tunnel
    finally:
        if child:
            child.close()


_PRIORITY = (RATE_LIMITED, UDP_QUIC_BLOCKED, NETWORK_BLOCKED, BINARY_INVALID, URL_UNREACHABLE, NO_URL_TIMEOUT,
             UNKNOWN)


def dominant_kind(attempts):
    kinds = {a.kind for a in attempts}
    return next((k for k in _PRIORITY if k in kinds), UNKNOWN)


def open_tunnel(port, *, binary=None, binary_error=None, strategies=None, timeouts=None, redact=None,
                registry=None, on_status=lambda e: None, log=lambda *_: None, verify=check_public,
                sleep=time.sleep, clock=time.monotonic, rng=random.random, have_ssh=None):
    """Run the whole chain; return a Tunnel or raise TunnelFailure with every attempt recorded.

    `binary_error` marks cloudflared as unavailable without stopping the SSH based fallbacks. After a
    Cloudflare rate limit the second cloudflared protocol is skipped (same quick-tunnel API request).
    """
    timeouts = timeouts or Timeouts()
    redact = redact or Redactor()
    chain = strategies if strategies is not None else default_chain(binary)
    ssh_ok = shutil.which("ssh") is not None if have_ssh is None else have_ssh
    deadline = clock() + timeouts.total
    attempts, n_done = [], 0
    planned = max(1, len(chain) * timeouts.rounds)
    for rnd in range(timeouts.rounds):
        skip_cf = False
        for strat in chain:
            if clock() >= deadline:
                break
            if strat.provider == "cloudflared":
                if binary_error or not strat.binary:
                    attempts.append(Attempt(strat.provider, strat.label, BINARY_INVALID,
                                            binary_error or "the cloudflared program is not available", 0.0))
                    log(f"Skipping {strat.label}: cloudflared is not usable.")
                    continue
                if skip_cf:
                    log(f"Skipping {strat.label}: Cloudflare already refused the request this round.")
                    continue
            elif strat.stdin and not ssh_ok:
                attempts.append(Attempt(strat.provider, strat.label, BINARY_INVALID, "ssh is not installed", 0.0))
                continue
            n_done += 1
            on_status({"phase": "opening", "attempt": min(n_done, planned), "of": planned,
                       "provider": strat.label, "round": rnd + 1})
            log(f"Opening tunnel with {strat.label} (attempt {min(n_done, planned)}/{planned})...")
            try:
                tunnel = _attempt(strat, port, redact=redact, registry=registry, timeouts=timeouts,
                                  verify=verify, clock=clock, on_status=on_status, deadline=deadline,
                                  attempt_no=min(n_done, planned), total_attempts=planned)
                tunnel.attempts = attempts
                log(f"Tunnel ready via {strat.label}.")
                return tunnel
            except _AttemptFailed as failed:
                a = failed.attempt
                attempts.append(a)
                log(f"{strat.label} failed ({a.kind}): {(a.detail.splitlines() or [''])[-1][:140]}")
                on_status({"phase": "attempt_failed", "provider": strat.label, "kind": a.kind,
                           "attempt": min(n_done, planned), "of": planned})
                if strat.provider == "cloudflared" and (
                        a.kind in (RATE_LIMITED, BINARY_INVALID)
                        or (a.kind == NETWORK_BLOCKED and "quick tunnel" in a.detail.lower())):
                    skip_cf = True
            pause = min(timeouts.backoff_cap, timeouts.backoff_base * 2 ** (n_done - 1)) * (0.75 + 0.5 * rng())
            if clock() + pause < deadline:
                sleep(pause)
    kind = dominant_kind(attempts)
    last = attempts[-1].detail.splitlines()[-1][:160] if attempts and attempts[-1].detail else ""
    raise TunnelFailure("No tunnel provider could be opened (%s). %s" % (kind, last), kind, attempts, last)
