"""Find, download and verify the cloudflared binary.

A binary is only trusted after it is an ELF file, is executable and `--version` runs.
Downloads try the official GitHub `latest` URL and then a pinned known-good version.
"""
import os
import platform
import shutil
import subprocess
import time
import urllib.request
from pathlib import Path

from .tunnel_diag import BINARY_INVALID, NETWORK_BLOCKED, TunnelFailure

PINNED_VERSION = "2026.3.0"
BASE = "https://github.com/cloudflare/cloudflared/releases"
ARCH = {"x86_64": "amd64", "amd64": "amd64", "aarch64": "arm64", "arm64": "arm64", "armv7l": "arm"}
MIN_SIZE = 1_000_000  # the real binary is tens of MB; HTML error pages are far smaller


def release_urls(machine=None):
    arch = ARCH.get(machine or platform.machine())
    if not arch:
        raise TunnelFailure("Unsupported CPU type for cloudflared: %s" % (machine or platform.machine()),
                            BINARY_INVALID)
    name = "cloudflared-linux-" + arch
    return [f"{BASE}/latest/download/{name}", f"{BASE}/download/{PINNED_VERSION}/{name}"]


def verify_binary(path, run=subprocess.run):
    """Return (ok, reason). Never raises."""
    path = Path(path)
    try:
        if not path.is_file():
            return False, "file is missing"
        size = path.stat().st_size
        with path.open("rb") as f:
            head = f.read(4)
        if head != b"\x7fELF":
            kind = "an HTML page" if head[:1] == b"<" else "not an executable program"
            return False, f"downloaded file is {kind} ({size} bytes)"
        if size < MIN_SIZE:
            return False, f"file is too small ({size} bytes)"
        if not os.access(path, os.X_OK):
            path.chmod(0o700)
        done = run([str(path), "--version"], capture_output=True, text=True, timeout=15)
        text = (done.stdout or "") + (done.stderr or "")
        if done.returncode != 0 or "cloudflared" not in text.lower():
            return False, "--version failed (exit %s): %s" % (done.returncode, text.strip()[:120])
        return True, text.strip().splitlines()[0][:120] if text.strip() else "ok"
    except (OSError, subprocess.SubprocessError) as exc:
        return False, type(exc).__name__ + ": " + str(exc)[:120]


def _download(url, dest, timeout):
    req = urllib.request.Request(url, headers={"User-Agent": "MotionSalt-Colab"})
    with urllib.request.urlopen(req, timeout=timeout) as res, open(dest, "wb") as f:
        shutil.copyfileobj(res, f)


def ensure_cloudflared(cache_dir="/content", *, log=print, fetch=_download, verify=verify_binary,
                       sleep=time.sleep, machine=None, which=shutil.which, tries_per_url=2, timeout=40):
    """Return (path, version_text). Raise TunnelFailure(binary_invalid|network_blocked) otherwise."""
    problems = []
    installed = which("cloudflared")
    if installed:
        ok, why = verify(installed)
        if ok:
            return installed, why
        problems.append(f"installed cloudflared unusable: {why}")
    urls = release_urls(machine)
    cache = Path(cache_dir) / (".msd-cloudflared-" + PINNED_VERSION)
    if cache.exists():
        ok, why = verify(cache)
        if ok:
            return str(cache), why
        log("Cached cloudflared is not valid (%s); downloading again." % why)
        cache.unlink(missing_ok=True)
    cache.parent.mkdir(parents=True, exist_ok=True)
    part = cache.with_suffix(".part")
    network_errors = 0
    attempts = 0
    for url in urls:
        for n in range(tries_per_url):
            attempts += 1
            try:
                part.unlink(missing_ok=True)
                fetch(url, str(part), timeout)
                part.chmod(0o700)
                ok, why = verify(part)
                if ok:
                    part.replace(cache)
                    return str(cache), why
                problems.append(why)
                log("cloudflared download rejected: " + why)
            except Exception as exc:  # noqa: BLE001
                network_errors += 1
                problems.append(type(exc).__name__ + ": " + str(exc)[:120])
                log("cloudflared download failed: " + problems[-1])
            finally:
                part.unlink(missing_ok=True)
            if n + 1 < tries_per_url:
                sleep(1.5 * (n + 1))
    kind = NETWORK_BLOCKED if network_errors == attempts else BINARY_INVALID
    raise TunnelFailure("Could not get a working cloudflared program. " + "; ".join(problems[-3:]),
                        kind, detail="\n".join(problems[-6:]))
