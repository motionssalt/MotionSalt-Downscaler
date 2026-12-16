"""Find non-terminal jobs whose lease expired and re-dispatch them (the workflow concurrency group and
the lease check in pipeline.py both guard against duplicates). Dispatch carries only opaque job id."""
from __future__ import annotations

import base64
import json
import os
import subprocess
import sys
import time
import uuid

sys.path.insert(0, os.path.dirname(__file__))
import storage


def gh(args, inp=None):
    r = subprocess.run(["gh", *args], input=inp, capture_output=True, timeout=120)
    if r.returncode != 0:
        raise RuntimeError(r.stderr.decode(errors="replace") or "gh failed")
    return r.stdout.decode()


def _gh_optional(args):
    try:
        return gh(args)
    except RuntimeError:
        return None


def _latest_run_for_job(proc_repo: str, job_id: str) -> dict | None:
    raw = _gh_optional(["api", f"repos/{proc_repo}/actions/workflows/msd-process.yml/runs?event=workflow_dispatch&per_page=30"])
    if not raw:
        return None
    runs = [
        r for r in json.loads(raw).get("workflow_runs", [])
        if r.get("display_title") == f"msd-{job_id}"
    ]
    return max(runs, key=lambda r: r.get("id", 0), default=None)


def sweep_once(
    repo: str,
    proc: str,
    ref: str = "main",
    *,
    gh_fn=None,
    now: float | None = None,
) -> list[str]:
    call = gh_fn or gh
    now = time.time() if now is None else now
    try:
        listing = call(["api", f"repos/{repo}/contents/state"])
    except RuntimeError:
        print("no state files")
        return []
    entries = json.loads(listing)
    states: list[dict] = []
    for e in entries:
        name = e.get("name", "")
        if name.endswith(".prev.json") or not name.endswith(".json"):
            continue
        try:
            raw = call(["api", f"repos/{repo}/contents/{e['path']}"])
            doc = json.loads(base64.b64decode(json.loads(raw)["content"]).decode())
            if isinstance(doc, dict) and doc.get("job_id"):
                states.append(doc)
        except Exception:
            continue

    restarted: list[str] = []
    for jid in storage.sweeper_candidates(states, now):
        st = next(s for s in states if s.get("job_id") == jid)
        if st.get("sweeper_at") and now - float(st["sweeper_at"]) < 600:
            continue
        # Confirm job manifest still exists.
        try:
            call(["api", f"repos/{repo}/contents/jobs/{jid}.json"])
        except RuntimeError:
            continue

        store = storage.GhContentsStore(call, repo, jid)
        latest = _latest_run_for_job(proc, jid) if gh_fn is None else None
        if latest:
            r_status = latest.get("status")
            r_concl = latest.get("conclusion")
            if r_status in ("queued", "in_progress", "waiting", "pending", "requested"):
                continue
            if r_status == "completed" and r_concl == "cancelled":
                try:
                    cur = store.read()
                    cur["status"] = "cancelled"
                    cur["lease_owner"] = None
                    cur["lease_expiry"] = 0
                    store.write(cur, cur.get("version"))
                except Exception:
                    pass
                continue

        try:
            cur = store.read()
            if not storage.lease_expired(cur, now) or cur.get("status") in ("done", "failed", "cancelled", "needs_attention"):
                continue
            cur["sweeper_at"] = now
            cur = store.write(cur, cur.get("version"))
        except Exception:
            continue

        gen = int(cur.get("handover_generation") or 0)
        hid = f"sweep-{uuid.uuid4().hex[:12]}"
        call([
            "workflow", "run", "msd-process.yml", "-R", proc, "--ref", ref,
            "-f", f"job_id={jid}",
            "-f", f"generation={gen}",
            "-f", f"handover_id={hid}",
        ])
        restarted.append(jid)
        print(f"restarted job {jid} gen={gen}")
    return restarted


def main():
    repo = os.environ["STORE_REPO"]
    proc = os.environ["PROCESS_REPO"]
    ref = os.environ.get("PROCESS_REF", "main")
    sweep_once(repo, proc, ref)


if __name__ == "__main__":
    main()
