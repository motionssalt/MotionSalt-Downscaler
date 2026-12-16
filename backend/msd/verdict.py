"""Why was the session lost? Same rules as the app's classifier; both are tested against
tests/vectors/verdicts.json. Rules are documented in docs/TROUBLESHOOTING.md."""

SILENT_AFTER_S = 720  # 10-minute KV heartbeat plus up to 60 s propagation and margin


def classify(diag, silent_s):
    """diag: last snapshot (or None). silent_s: seconds since the last heartbeat."""
    if not diag:
        return "NO_SIGNAL"
    tunnel = diag.get("tunnel") or {}
    reason = diag.get("reason")
    if reason == "user_stopped":
        return "STOPPED_BY_USER"
    if reason in ("sigint", "cell_interrupted"):
        return "CELL_STOPPED"
    if reason is None and silent_s < SILENT_AFTER_S:
        return "TUNNEL_DOWN" if tunnel.get("alive") is False else "ALIVE"
    used, total = (diag.get("ram_mb") or [0, 0])[:2]
    if diag.get("oom") or diag.get("mem_level") == "critical" or (total and used / total >= 0.9):
        return "OUT_OF_MEMORY"
    if reason == "crash":
        return "CRASHED"
    if reason in ("sigterm", "atexit") or not diag.get("busy"):
        return "RUNTIME_STOPPED"
    return "NO_SIGNAL"
