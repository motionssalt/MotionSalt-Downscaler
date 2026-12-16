"""Plain-language explanations of tunnel failures and the redacted diagnostics text.

Nothing here ever includes the session token or a connection code: every line passes through a
Redactor before it is stored or shown.
"""
import datetime
import platform
import sys

from .tunnel_diag import (BINARY_INVALID, NETWORK_BLOCKED, NO_URL_TIMEOUT, RATE_LIMITED, UDP_QUIC_BLOCKED,
                          UNKNOWN, URL_UNREACHABLE, Redactor)

_RERUN = "Wait about a minute, then run this cell again."
_NEW_RUNTIME = ("Still failing? Choose Runtime > Disconnect and delete runtime, connect again, and run this "
                "cell. A new runtime usually gets a different network address.")
_COPY = "Open Show details, tap Copy diagnostics and send the text to the developer."

# kind -> (what happened, likely reason, numbered steps)
EXPLANATIONS = {
    RATE_LIMITED: (
        "Cloudflare refused to open a tunnel for this Colab machine.",
        "Many Colab users share the same network address and Cloudflare limits free tunnels per address. "
        "The backup connection methods did not work either.",
        ["Wait about 10 minutes, then run this cell again.", _NEW_RUNTIME, _COPY]),
    NETWORK_BLOCKED: (
        "This Colab runtime could not reach the tunnel services.",
        "Name lookup or a secure web connection to the tunnel services failed. This is usually a short "
        "network problem on the Colab side.",
        [_RERUN, _NEW_RUNTIME, _COPY]),
    UDP_QUIC_BLOCKED: (
        "The fast connection type (QUIC) is blocked on this runtime and the standard one did not work either.",
        "Colab sometimes blocks the traffic type used by the first connection method.",
        [_RERUN, _NEW_RUNTIME, _COPY]),
    BINARY_INVALID: (
        "The tunnel program could not be downloaded or started.",
        "The download from GitHub was blocked, incomplete or not made for this computer type.",
        [_RERUN, _NEW_RUNTIME, _COPY]),
    NO_URL_TIMEOUT: (
        "The tunnel services did not give an address in time.",
        "The services were too slow or busy right now.",
        [_RERUN, _NEW_RUNTIME, _COPY]),
    URL_UNREACHABLE: (
        "A tunnel address was created but it did not reach MotionSalt.",
        "New addresses sometimes need more than a minute to start working, or the service was having trouble.",
        [_RERUN, _NEW_RUNTIME, _COPY]),
    UNKNOWN: (
        "The secure tunnel did not open.",
        "The tunnel services returned an error that is not one of the usual ones.",
        [_RERUN, _NEW_RUNTIME, _COPY]),
}


def explain(kind):
    return EXPLANATIONS.get(kind) or EXPLANATIONS[UNKNOWN]


def build_diagnostics(redact, *, headline, kind, attempts=(), probe_lines=(), tail=(), boot=None, extra=()):
    """One block of text a user can copy. `redact` is a Redactor (or any str->str callable)."""
    boot = boot or {}
    now = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%d %H:%M:%SZ")
    rows = [
        "MotionSalt Downscaler diagnostics",
        f"time: {now}",
        f"python: {sys.version.split()[0]}  platform: {platform.system()} {platform.machine()}",
        f"backend ref: {boot.get('ref', 'main')}" + (f" ({boot['ref_note']})" if boot.get("ref_note") else ""),
        f"gpu: {boot.get('gpu', 'unknown')}",
        f"result: {headline} [{kind}]",
    ]
    if boot.get("stages"):
        rows.append("stages: " + ", ".join(f"{name} {sec:.1f}s" for name, sec in boot["stages"]))
    if boot.get("cloudflared"):
        rows.append(f"cloudflared: {boot['cloudflared']}")
    rows.extend(extra)
    if attempts:
        rows.append("attempts:")
        for i, a in enumerate(attempts, 1):
            last = (a.detail.splitlines() or [""])[-1][:200]
            code = f", exit code {a.exit_code}" if a.exit_code is not None else ""
            rows.append(f" {i}. {a.label}: {a.kind} after {a.seconds:.1f}s{code}"
                        f"{' (address announced)' if a.url_announced else ''} - {last}")
    if probe_lines:
        rows.append("network probe:")
        rows.extend(" " + line for line in probe_lines)
    if tail:
        rows.append("last tunnel output:")
        rows.extend(" " + line for line in list(tail)[-14:])
    text = "\n".join(rows)
    return (redact or Redactor())(text)
