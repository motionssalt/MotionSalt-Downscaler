"""Delete one job's private release, tag, jobs/<id>.json, staged torrents, and state files.
Guarded: only a release the app owns (stored release id + tag matching job-<uuid>) is ever deleted;
never by name pattern, listing order, or 'latest'."""
from __future__ import annotations

import json
import os
import subprocess
import sys

sys.path.insert(0, os.path.dirname(__file__))
import storage


def gh(args, inp=None):
    r = subprocess.run(["gh", *args], input=inp, capture_output=True, timeout=120)
    if r.returncode:
        raise RuntimeError(r.stderr.decode(errors="replace") or "gh failed")
    return r.stdout.decode()


def _exists(repo: str, path: str, gh_fn=gh) -> str | None:
    try:
        data = json.loads(gh_fn(["api", f"repos/{repo}/contents/{path}"]))
        return data.get("sha") if isinstance(data, dict) else None
    except RuntimeError:
        return None


def _delete_path(repo: str, path: str, gh_fn=gh):
    sha = _exists(repo, path, gh_fn=gh_fn)
    if sha:
        gh_fn(["api", "--method", "DELETE", f"repos/{repo}/contents/{path}", "-f", "message=cleanup", "-f", f"sha={sha}"])


def cleanup(repo: str, job_id: str, release_id: int, known_jobs: dict, *, gh_fn=gh) -> dict:
    tag = f"job-{job_id}"
    rel = json.loads(gh_fn(["api", f"repos/{repo}/releases/{release_id}"]))
    job = known_jobs.get(job_id)
    if not storage.may_delete_release(rel, job, known_jobs):
        return {"deleted": False, "reason": "guard_refused"}

    gh_fn(["api", "--method", "DELETE", f"repos/{repo}/releases/{release_id}"])
    try:
        gh_fn(["api", "--method", "DELETE", f"repos/{repo}/git/refs/tags/{tag}"])
    except RuntimeError:
        pass

    # Delete staged job directory contents (e.g. jobs/<id>/t0.torrent) if present.
    try:
        dir_items = json.loads(gh_fn(["api", f"repos/{repo}/contents/jobs/{job_id}"]))
        if isinstance(dir_items, list):
            for entry in dir_items:
                if entry.get("path") and entry.get("sha"):
                    gh_fn([
                        "api", "--method", "DELETE", f"repos/{repo}/contents/{entry['path']}",
                        "-f", "message=cleanup", "-f", f"sha={entry['sha']}",
                    ])
    except RuntimeError:
        pass

    for path in (f"jobs/{job_id}.json", f"state/{job_id}.json", f"state/{job_id}.prev.json"):
        _delete_path(repo, path, gh_fn=gh_fn)

    # Re-query GitHub to confirm release, tag, and files are all gone.
    release_gone = False
    tag_gone = False
    try:
        gh_fn(["api", f"repos/{repo}/releases/tags/{tag}"])
    except RuntimeError:
        release_gone = True
    try:
        gh_fn(["api", f"repos/{repo}/git/refs/tags/{tag}"])
    except RuntimeError:
        tag_gone = True
    files_gone = not any(_exists(repo, p, gh_fn=gh_fn) for p in (f"jobs/{job_id}.json", f"state/{job_id}.json"))
    return {
        "deleted": release_gone and tag_gone and files_gone,
        "release_gone": release_gone,
        "tag_gone": tag_gone,
        "files_gone": files_gone,
    }


if __name__ == "__main__":
    job_id, rid = sys.argv[1], int(sys.argv[2])
    print(json.dumps(cleanup(os.environ["STORE_REPO"], job_id, rid, {job_id: {"job_id": job_id, "release_id": rid}})))
