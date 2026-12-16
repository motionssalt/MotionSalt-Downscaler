"""Find non-terminal jobs whose lease expired and re-dispatch them (the workflow concurrency group and
the lease check in pipeline.py both guard against duplicates). Dispatch carries only the job id."""
import base64, json, os, subprocess, sys, time, uuid
sys.path.insert(0, os.path.dirname(__file__))
import storage

def gh(args):
    r = subprocess.run(["gh", *args], capture_output=True, timeout=120)
    return r.stdout.decode() if r.returncode == 0 else None

def main():
    repo, proc, ref = os.environ["STORE_REPO"], os.environ["PROCESS_REPO"], os.environ.get("PROCESS_REF", "main")
    listing = gh(["api", f"repos/{repo}/contents/state"])
    if not listing:
        print("no state files"); return
    states = []
    for e in json.loads(listing):
        if e["name"].endswith(".prev.json") or not e["name"].endswith(".json"):
            continue
        raw = gh(["api", f"repos/{repo}/contents/{e['path']}"])
        try:
            states.append(json.loads(base64.b64decode(json.loads(raw)["content"])))
        except Exception:
            continue
    now = time.time()
    for jid in storage.sweeper_candidates(states, now):
        st = next(s for s in states if s.get("job_id") == jid)
        if st.get("sweeper_at") and now - st["sweeper_at"] < 600:
            continue  # backoff between restarts
        gh(["workflow", "run", "msd-process.yml", "-R", proc, "--ref", ref, "-f", f"job_id={jid}",
            "-f", f"handover_id=sweep-{uuid.uuid4().hex[:12]}"])
        print("restarted one job")
main()
