#!/usr/bin/env python3
"""Drives real GitHub Actions simulation runs. Token only from MSD_GH_TOKEN. Test tooling, not shipped in the app."""
import base64, json, os, sys, time, uuid, urllib.request, urllib.error

TOK = os.environ["MSD_GH_TOKEN"]
OWNER = "motionssalt"
PROC = f"{OWNER}/MotionSalt-Downscaler"
STORE = f"{OWNER}/motionsalt-download-runner"


def api(method, path, body=None, raw=False, ok404=False):
    url = path if path.startswith("http") else f"https://api.github.com/{path}"
    req = urllib.request.Request(url, method=method, data=json.dumps(body).encode() if body is not None else None)
    req.add_header("Authorization", f"Bearer {TOK}")
    req.add_header("Accept", "application/vnd.github+json")
    req.add_header("X-GitHub-Api-Version", "2022-11-28")
    for attempt in range(4):
        try:
            with urllib.request.urlopen(req, timeout=60) as r:
                data = r.read()
                return data if raw else (json.loads(data) if data else {})
        except urllib.error.HTTPError as e:
            if e.code == 404 and ok404:
                return None
            if e.code >= 500 and attempt < 3:
                time.sleep(2 ** attempt); continue
            raise RuntimeError(f"{method} {path.split('?')[0]} -> {e.code} {e.read()[:200]!r}")


def put_file(repo, path, obj):
    cur = api("GET", f"repos/{repo}/contents/{path}", ok404=True)
    body = {"message": "sim stage", "content": base64.b64encode(json.dumps(obj).encode()).decode()}
    if cur:
        body["sha"] = cur["sha"]
    return api("PUT", f"repos/{repo}/contents/{path}", body)


def get_file(repo, path):
    r = api("GET", f"repos/{repo}/contents/{path}", ok404=True)
    return json.loads(base64.b64decode(r["content"])) if r else None


def stage(job_id, job):
    put_file(STORE, f"jobs/{job_id}.json", job)


def dispatch(job_id, generation=None, handover_id=None):
    inputs = {"job_id": job_id}
    if generation is not None:
        inputs["generation"] = str(generation)
    if handover_id:
        inputs["handover_id"] = handover_id
    api("POST", f"repos/{PROC}/actions/workflows/msd-process.yml/dispatches", {"ref": "main", "inputs": inputs})


def runs_for(job_id):
    r = api("GET", f"repos/{PROC}/actions/workflows/msd-process.yml/runs?per_page=50&event=workflow_dispatch")
    return sorted([x for x in r["workflow_runs"] if x["name"] == f"msd-{job_id}"], key=lambda x: x["created_at"])


def wait_runs(job_id, timeout=3 * 3600, quiet_after=120, poll=20):
    """Wait until all runs for job are completed and no new run appears for quiet_after seconds."""
    t0 = time.time(); last_active = time.time()
    while time.time() - t0 < timeout:
        rs = runs_for(job_id)
        if any(r["status"] != "completed" for r in rs):
            last_active = time.time()
        elif rs and time.time() - last_active > quiet_after:
            return rs
        time.sleep(poll)
    raise TimeoutError("runs did not settle")


def release(job_id):
    return api("GET", f"repos/{STORE}/releases/tags/job-{job_id}", ok404=True)


def state(job_id):
    return get_file(STORE, f"state/{job_id}.json")


def new_id():
    return uuid.uuid4().hex[:24]


def summarize(rs):
    return [(r["id"], r["status"], r["conclusion"], r["created_at"], r["updated_at"]) for r in rs]
