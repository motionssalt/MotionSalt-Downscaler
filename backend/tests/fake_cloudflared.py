#!/usr/bin/env python3
"""Scripted stand-in for `cloudflared` and for ssh-based providers (tests only).

Scenario per protocol comes from FAKE_CF_PLAN, e.g. "http2=rate_limit,quic=ok,default=ok".
The token to leak in the `leaks` scenario comes from FAKE_CF_SECRET.
"""
import os
import sys
import time

args = sys.argv[1:]
if args[:1] == ["--version"]:
    print("cloudflared version 2026.0.0-fake")
    sys.exit(0)
proto = "default"
if "--protocol" in args:
    proto = args[args.index("--protocol") + 1]
plan = dict(p.split("=", 1) for p in os.environ.get("FAKE_CF_PLAN", "default=ok").split(",") if "=" in p)
scenario = plan.get(proto, plan.get("default", "ok"))
name = os.environ.get("FAKE_CF_NAME", "fake-tunnel-" + proto)
URL = f"https://{name}.trycloudflare.com"
BANNER = (f"INF Requesting new quick Tunnel on trycloudflare.com...\n"
          f"INF |  Your quick Tunnel has been created! Visit it at (it may take some time to be reachable):  |\n"
          f"INF |  {URL}  |")


def out(text):
    print(text, flush=True)


if scenario == "ok":
    out(BANNER)
    time.sleep(120)
elif scenario == "rate_limit":
    out("INF Requesting new quick Tunnel on trycloudflare.com...")
    out("failed to unmarshal quick Tunnel: invalid character 'e' looking for beginning of value")
    sys.exit(1)
elif scenario == "net_error":
    out("INF Requesting new quick Tunnel on trycloudflare.com...")
    out('failed to request quick Tunnel: Post "https://api.trycloudflare.com/tunnel": dial tcp: lookup api.trycloudflare.com: no such host')
    sys.exit(1)
elif scenario == "quic_fail":
    out("INF Requesting new quick Tunnel on trycloudflare.com...")
    out('ERR Failed to dial a quic connection error="failed to dial to edge with quic: timeout: no recent network activity"')
    sys.exit(1)
elif scenario == "quic_hang":
    # Real cloudflared announces a URL over HTTPS, then hangs in a QUIC retry loop when UDP/7844 is blocked.
    out(BANNER)
    time.sleep(0.3)
    out('ERR Failed to dial a quic connection error="failed to dial to edge with quic: timeout: no recent network activity"')
    time.sleep(120)
elif scenario == "no_url":
    out("INF Requesting new quick Tunnel on trycloudflare.com...")
    time.sleep(120)
elif scenario == "url_dead":
    out(BANNER)
    time.sleep(120)
elif scenario == "dies":
    out(BANNER)
    time.sleep(float(os.environ.get("FAKE_CF_LIFE", "1.5")))
    out("ERR connection lost")
    sys.exit(2)
elif scenario == "api_url_only":
    out('failed to request quick Tunnel: Post "https://api.trycloudflare.com/tunnel": connection reset by peer')
    sys.exit(1)
elif scenario == "leaks":
    secret = os.environ.get("FAKE_CF_SECRET", "SECRETTOKEN123")
    out(f"DBG authorization: Bearer {secret}")
    out(f"DBG token is {secret} and code MSD1.eyJ2IjoxfQabcdef")
    out(BANNER)
    time.sleep(120)
elif scenario == "bad_format":
    sys.stderr.write("cannot execute binary file: Exec format error\n")
    sys.exit(126)
else:
    out("weird unknown output")
    sys.exit(3)
