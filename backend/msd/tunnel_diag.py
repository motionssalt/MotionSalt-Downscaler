"""Tunnel diagnostics: output redaction, failure classification and network probes.

Everything here is bounded in time and size, and never contains the session token or a
connection code (they are replaced before text is stored or shown).
"""
import concurrent.futures
import re
import socket
import ssl
import time
import urllib.request

RATE_LIMITED = "rate_limited"
NETWORK_BLOCKED = "network_blocked"
UDP_QUIC_BLOCKED = "udp_quic_blocked"
BINARY_INVALID = "binary_invalid"
NO_URL_TIMEOUT = "no_url_timeout"
URL_UNREACHABLE = "url_unreachable"
UNKNOWN = "unknown"
KINDS = (RATE_LIMITED, NETWORK_BLOCKED, UDP_QUIC_BLOCKED, BINARY_INVALID, NO_URL_TIMEOUT,
         URL_UNREACHABLE, UNKNOWN)

_ANSI = re.compile(r"\x1b\[[0-9;?]*[ -/]*[@-~]|\x1b\][^\x07]*\x07")
_CODE = re.compile(r"MSU1\.[A-Za-z0-9_\-=%]+")
_BEARER = re.compile(r"(?i)(bearer\s+|token=|x-downscaler-token:\s*)[A-Za-z0-9_\-\.=]{8,}")
MAX_LINE = 400


class Redactor:
    """Replaces registered secrets, connection codes and bearer-like values."""

    def __init__(self, secrets=()):
        self._secrets = []
        for s in secrets:
            self.add(s)

    def add(self, secret):
        if secret and len(str(secret)) >= 6 and str(secret) not in self._secrets:
            self._secrets.append(str(secret))

    def __call__(self, text):
        text = _ANSI.sub("", str(text))
        for s in self._secrets:
            text = text.replace(s, "[redacted]")
        text = _CODE.sub("MSU1.[redacted]", text)
        text = _BEARER.sub(lambda m: m.group(1) + "[redacted]", text)
        return text


_BINARY = re.compile(r"exec format error|cannot execute binary|bad cpu type|"
                     r"permission denied.*(cloudflared|/content|/tmp)|"
                     r"(cloudflared|ssh)(: |\s+)(command )?not found|"
                     r"(cloudflared|/content/\S+): no such file or directory|"
                     r"syntax error near unexpected|not a valid (elf|executable)|text file busy", re.I)
_RATE = re.compile(r"\b1015\b|\b429\b|too many requests|rate.?limit|"
                   r"failed to unmarshal quick tunnel|invalid character 'e' looking for beginning|"
                   r"error code: 10\d\d|quick tunnels? (are )?(temporarily )?disabled", re.I)
_QUIC = re.compile(r"failed to dial (to edge )?with quic|failed to dial a quic connection|"
                   r"no recent network activity|quic.*(timeout|timed out|blocked)|"
                   r"(timeout|timed out).*quic|serve tunnel error.*quic", re.I)
_NET = re.compile(r"failed to request quick tunnel|no such host|could not resolve host|"
                  r"temporary failure in name resolution|name or service not known|"
                  r"network is unreachable|no route to host|connection refused|connection timed out|"
                  r"connection reset|forcibly closed|tls handshake timeout|i/o timeout|"
                  r"context deadline exceeded|connect: .*unreachable|dial tcp|"
                  r"connection closed by|kex_exchange_identification|banner exchange|"
                  r"operation timed out|unable to resolve|get(addr)?info", re.I)


def classify(text, *, exit_code=None, timed_out=False, announced=False, probe_failed=False):
    """Return one of KINDS for a failed attempt, from its (already redacted) output."""
    text = text or ""
    if announced and probe_failed:
        # The provider printed an address but the server was never reachable through it; the
        # output may still say why (QUIC blocked after the banner, rate limit on the edge).
        if _QUIC.search(text):
            return UDP_QUIC_BLOCKED
        return URL_UNREACHABLE
    if _BINARY.search(text):
        return BINARY_INVALID
    if _RATE.search(text):
        return RATE_LIMITED
    if _QUIC.search(text):
        return UDP_QUIC_BLOCKED
    if _NET.search(text):
        return NETWORK_BLOCKED
    if announced:
        return URL_UNREACHABLE
    if timed_out:
        return NO_URL_TIMEOUT
    return UNKNOWN


class RingBuffer:
    """Bounded, redacted tail of a process's output."""

    def __init__(self, redact, lines=60):
        self.redact, self.lines, self._items = redact, lines, []

    def add(self, line):
        line = self.redact(line.rstrip("\r\n"))[:MAX_LINE]
        if line.strip():
            self._items.append(line)
            del self._items[:-self.lines]

    def tail(self, n=12):
        return list(self._items[-n:])

    def text(self, n=None):
        return "\n".join(self._items[-n:] if n else self._items)


class Attempt:
    """The record of one tunnel attempt, safe to show to the user."""

    def __init__(self, provider, label, kind=UNKNOWN, detail="", seconds=0.0, url_announced=False,
                 exit_code=None):
        self.provider, self.label, self.kind = provider, label, kind
        self.detail, self.seconds = detail, seconds
        self.url_announced, self.exit_code = url_announced, exit_code

    def as_dict(self):
        return {"provider": self.provider, "label": self.label, "kind": self.kind,
                "seconds": round(self.seconds, 1), "url_announced": self.url_announced,
                "exit_code": self.exit_code, "detail": self.detail}


class TunnelFailure(RuntimeError):
    """Every strategy failed (or one attempt did). Carries redacted attempts for the card."""

    def __init__(self, message, kind=UNKNOWN, attempts=(), detail=""):
        super().__init__(message)
        self.kind, self.attempts, self.detail = kind, list(attempts), detail


# --- network probes -------------------------------------------------------------------------

def _dns(host):
    t = time.monotonic()
    try:
        addrs = {a[4][0] for a in socket.getaddrinfo(host, 443, type=socket.SOCK_STREAM)}
        return {"ok": True, "detail": f"{len(addrs)} address(es)", "ms": int((time.monotonic() - t) * 1000)}
    except OSError as exc:
        return {"ok": False, "detail": type(exc).__name__ + ": " + str(exc)[:120],
                "ms": int((time.monotonic() - t) * 1000)}


def _https(url, timeout):
    t = time.monotonic()
    req = urllib.request.Request(url, headers={"User-Agent": "MotionSalt-diagnostics"})
    try:
        with urllib.request.urlopen(req, timeout=timeout, context=ssl.create_default_context()) as r:
            code = r.status
    except urllib.error.HTTPError as exc:
        code = exc.code  # any HTTP answer proves the host is reachable
    except Exception as exc:  # noqa: BLE001
        return {"ok": False, "detail": type(exc).__name__ + ": " + str(getattr(exc, "reason", exc))[:120],
                "ms": int((time.monotonic() - t) * 1000)}
    return {"ok": True, "detail": f"HTTP {code}", "ms": int((time.monotonic() - t) * 1000)}


def _udp_dns(timeout):
    """UDP egress check: a real DNS query over UDP to 1.1.1.1 and 8.8.8.8 must be answered."""
    query = (b"\x12\x34\x01\x00\x00\x01\x00\x00\x00\x00\x00\x00\x07example\x03com\x00\x00\x01\x00\x01")
    last = "no answer"
    for server in ("1.1.1.1", "8.8.8.8"):
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.settimeout(timeout)
        try:
            s.sendto(query, (server, 53))
            data, _ = s.recvfrom(512)
            if data[:2] == b"\x12\x34":
                return {"ok": True, "detail": "UDP reply from " + server}
        except OSError as exc:
            last = type(exc).__name__
        finally:
            s.close()
    return {"ok": False, "detail": "no UDP reply (" + last + ")"}


def _tcp(host, port, family, timeout):
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False
    except Exception:  # noqa: BLE001
        return False


def ip_families(timeout=3):
    v4 = _tcp("1.1.1.1", 443, socket.AF_INET, timeout)
    v6 = _tcp("2606:4700:4700::1111", 443, socket.AF_INET6, timeout)
    return {"ipv4": v4, "ipv6": v6}


def probe_network(timeout=4, budget=10):
    """DNS + HTTPS reachability to Cloudflare's quick tunnel API and GitHub, UDP egress, IP families.

    Runs in parallel with a hard overall budget; always returns a dict (never raises).
    """
    jobs = {
        "dns_trycloudflare_api": lambda: _dns("api.trycloudflare.com"),
        "dns_github": lambda: _dns("github.com"),
        "https_trycloudflare_api": lambda: _https("https://api.trycloudflare.com/", timeout),
        "https_github": lambda: _https("https://github.com/", timeout),
        "udp_egress": lambda: _udp_dns(timeout),
        "ip_families": lambda: ip_families(timeout),
    }
    out = {}
    pool = concurrent.futures.ThreadPoolExecutor(max_workers=len(jobs))
    futures = {k: pool.submit(fn) for k, fn in jobs.items()}
    deadline = time.monotonic() + budget
    for key, fut in futures.items():
        try:
            out[key] = fut.result(max(0.1, deadline - time.monotonic()))
        except Exception as exc:  # noqa: BLE001
            out[key] = {"ok": False, "detail": "probe " + type(exc).__name__}
    pool.shutdown(wait=False, cancel_futures=True)
    return out


def format_probe(report):
    """Human-readable lines for a probe report."""
    names = {"dns_trycloudflare_api": "DNS api.trycloudflare.com", "dns_github": "DNS github.com",
             "https_trycloudflare_api": "HTTPS api.trycloudflare.com", "https_github": "HTTPS github.com",
             "udp_egress": "UDP egress", "ip_families": "IP families"}
    lines = []
    for key, label in names.items():
        val = report.get(key)
        if val is None:
            continue
        if key == "ip_families":
            lines.append(f"{label}: IPv4 {'yes' if val.get('ipv4') else 'no'}, IPv6 {'yes' if val.get('ipv6') else 'no'}")
        else:
            lines.append(f"{label}: {'OK' if val.get('ok') else 'FAILED'} - {val.get('detail', '')}")
    return lines
