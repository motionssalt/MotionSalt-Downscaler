"""Delete one job's private release, tag, jobs/<id>.json and state files. Guarded: only a release the
app owns (stored release id + tag matching job-<uuid>) is ever deleted; never by name pattern or listing."""
from __future__ import annotations
import json, os, subprocess, sys
sys.path.insert(0, os.path.dirname(__file__))
import storage

def gh(args, inp=None):
    r = subprocess.run(["gh", *args], input=inp, capture_output=True, timeout=120)
    if r.returncode:
        raise RuntimeError("gh failed")
    return r.stdout.decode()

def exists(repo, path):
    try:
        return json.loads(gh(["api", f"repos/{repo}/contents/{path}"]))["sha"]
    except RuntimeError:
        return None

def cleanup(repo: str, job_id: str, release_id: int, known_jobs: dict) -> dict:
    tag = f"job-{job_id}"
    rel = json.loads(gh(["api", f"repos/{repo}/releases/{release_id}"]))
    job = known_jobs.get(job_id)
    if not storage.may_delete_release(rel, job, known_jobs):
        return {"deleted": False, "reason": "guard_refused"}
    gh(["api", "--method", "DELETE", f"repos/{repo}/releases/{release_id}"])
    try:
        gh(["api", "--method", "DELETE", f"repos/{repo}/git/refs/tags/{tag}"])
    except RuntimeError:
        pass
    for path in (f"jobs/{job_id}.json", f"state/{job_id}.json", f"state/{job_id}.prev.json"):
        sha = exists(repo, path)
        if sha:
            gh(["api", "--method", "DELETE", f"repos/{repo}/contents/{path}", "-f", "message=cleanup", "-f", f"sha={sha}"])
    gone = subprocess.run(["gh", "api", f"repos/{repo}/releases/tags/{tag}"], capture_output=True).returncode != 0
    files_gone = not any(exists(repo, p) for p in (f"jobs/{job_id}.json", f"state/{job_id}.json"))
    return {"deleted": gone and files_gone, "release_gone": gone, "files_gone": files_gone}

if __name__ == "__main__":
    job_id, rid = sys.argv[1], int(sys.argv[2])
    print(json.dumps(cleanup(os.environ["STORE_REPO"], job_id, rid, {job_id: {"job_id": job_id, "release_id": rid}})))
