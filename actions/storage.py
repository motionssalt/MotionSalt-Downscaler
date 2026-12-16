"""Release storage helpers: splitting, manifests, ledger, leases/CAS, deletion guards, handover logic.
Pure logic (no network) so it is fully unit-testable; pipeline.py wires it to the GitHub API."""
from __future__ import annotations

import base64
import hashlib
import json
import os
import re
import time
from pathlib import Path

ASSET_LIMIT = 2 * 1024**3          # GitHub documents strictly < 2 GiB per release asset
SAFETY_MARGIN = 64 * 1024**2
DEFAULT_PART_SIZE = ASSET_LIMIT - SAFETY_MARGIN
TAG_RE = re.compile(r"^job-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
PART_NAME_RE = re.compile(r"^(.+)\.part(\d{3,})$")
CHUNK = 1024 * 1024


def sha256_file(p: Path) -> str:
    h = hashlib.sha256()
    with open(p, "rb") as f:
        for b in iter(lambda: f.read(CHUNK), b""):
            h.update(b)
    return h.hexdigest()


def needs_split(size: int, limit: int = ASSET_LIMIT, margin: int = SAFETY_MARGIN) -> bool:
    return size > limit - margin


def split_iter(src: Path, outdir: Path, part_size: int = DEFAULT_PART_SIZE):
    """Generator: yields (part_path, entry) one part at a time so callers can upload and delete each
    part before the next is written (disk holds source + one part, never a full split copy).
    The generator's return value (StopIteration.value) is the manifest."""
    if part_size <= 0:
        raise ValueError("part_size must be positive")
    outdir.mkdir(parents=True, exist_ok=True)
    whole = hashlib.sha256()
    total = 0
    parts = []
    n = 0
    with open(src, "rb") as f:
        while True:
            n += 1
            name = f"{src.name}.part{n:03d}"
            h = hashlib.sha256()
            written = 0
            tmp = outdir / (name + ".tmp")
            with open(tmp, "wb") as o:
                while written < part_size:
                    b = f.read(min(CHUNK, part_size - written))
                    if not b:
                        break
                    o.write(b)
                    h.update(b)
                    whole.update(b)
                    written += len(b)
            if written == 0:
                tmp.unlink()
                break
            os.replace(tmp, outdir / name)
            entry = {"name": name, "size": written, "sha256": h.hexdigest()}
            parts.append(entry)
            total += written
            yield outdir / name, entry
            if written < part_size:
                break
    return {
        "original_name": src.name,
        "original_size": total,
        "original_sha256": whole.hexdigest(),
        "part_size": part_size,
        "parts": parts,
        "instructions": f"cat {src.name}.part* > {src.name} && sha256sum {src.name} # expect {whole.hexdigest()}",
    }


def split_file(src: Path, outdir: Path, part_size: int = DEFAULT_PART_SIZE) -> dict:
    """Eager split (all parts on disk); returns the manifest dict."""
    gen = split_iter(src, outdir, part_size)
    while True:
        try:
            next(gen)
        except StopIteration as stop:
            return stop.value


def validate_manifest(m: dict) -> None:
    for k in ("original_name", "original_size", "original_sha256", "parts"):
        if k not in m:
            raise ValueError(f"manifest missing {k}")
    names = [p["name"] for p in m["parts"]]
    exp = [f"{m['original_name']}.part{i:03d}" for i in range(1, len(names) + 1)]
    if names != exp:
        raise ValueError("manifest parts not contiguous/ordered")
    if sum(p["size"] for p in m["parts"]) != m["original_size"]:
        raise ValueError("manifest part sizes do not add up")


def reassemble(manifest: dict, partdir: Path, dest: Path, *, remove_parts: bool = True) -> Path:
    """Verify each part, concatenate in order, verify whole hash, then delete parts."""
    validate_manifest(manifest)
    missing = [p["name"] for p in manifest["parts"] if not (partdir / p["name"]).exists()]
    if missing:
        raise FileNotFoundError(f"missing parts: {', '.join(missing)}")
    for p in manifest["parts"]:
        fp = partdir / p["name"]
        if fp.stat().st_size != p["size"] or sha256_file(fp) != p["sha256"]:
            raise ValueError(f"part failed verification: {p['name']}")
    tmp = dest.with_suffix(dest.suffix + ".tmp")
    h = hashlib.sha256()
    with open(tmp, "wb") as o:
        for p in manifest["parts"]:
            with open(partdir / p["name"], "rb") as f:
                for b in iter(lambda: f.read(CHUNK), b""):
                    o.write(b)
                    h.update(b)
    if h.hexdigest() != manifest["original_sha256"]:
        tmp.unlink()
        raise ValueError("reassembled hash mismatch")
    os.replace(tmp, dest)
    if remove_parts:
        for p in manifest["parts"]:
            (partdir / p["name"]).unlink()
    return dest


def verify_upload(asset: dict | None, local: Path, remote_sha256: str | None) -> bool:
    """True only if asset exists, is uploaded, size and hash match. Gate for local deletion."""
    if not asset or asset.get("state") != "uploaded":
        return False
    if asset.get("size") != local.stat().st_size:
        return False
    return remote_sha256 is not None and remote_sha256 == sha256_file(local)


def disk_ok(free_bytes: int, source: int, output_est: int, split_copy: bool, reserve: int = 512 * 1024**2) -> bool:
    need = source + output_est + (output_est if split_copy else 0) + reserve
    return free_bytes >= need


# ---- ledger & split cleanup helpers ----

def record_ledger_entry(
    state: dict,
    job_id: str,
    source_file_id: str,
    asset_names: list[str],
    size: int,
    sha256: str,
    *,
    status: str = "verified",
    manifest_asset: str | None = None,
) -> dict:
    ledger = list(state.get("ledger") or [])
    entry = {
        "job_id": job_id,
        "source_file_id": source_file_id,
        "asset": asset_names[0] if len(asset_names) == 1 else (manifest_asset or asset_names[0]),
        "assets": list(asset_names),
        "size": size,
        "sha256": sha256,
        "manifest_asset": manifest_asset,
        "status": status,
    }
    ledger = [e for e in ledger if e.get("source_file_id") != source_file_id]
    ledger.append(entry)
    state["ledger"] = ledger
    return entry


def verify_ledger_against_release(ledger: list[dict], release_assets: list[dict]) -> tuple[list[dict], list[dict]]:
    """Cross-check ledger entries against live GitHub Release assets."""
    by_name = {a.get("name"): a for a in release_assets if a.get("state") == "uploaded" and a.get("name")}
    verified: list[dict] = []
    missing: list[dict] = []
    for entry in ledger or []:
        names = entry.get("assets") or ([entry["asset"]] if entry.get("asset") else [])
        if entry.get("manifest_asset") and entry["manifest_asset"] not in names:
            names = [*names, entry["manifest_asset"]]
        if not names or not all(n in by_name for n in names):
            missing.append(entry)
            continue
        if len(names) == 1 and not entry.get("manifest_asset"):
            a = by_name[names[0]]
            if entry.get("size") is not None and a.get("size") != entry.get("size"):
                missing.append(entry)
                continue
            d = a.get("digest")
            if isinstance(d, str) and d.startswith("sha256:") and entry.get("sha256"):
                if d[7:].lower() != entry["sha256"].lower():
                    missing.append(entry)
                    continue
        verified.append(entry)
    return verified, missing


def orphan_split_parts(release_assets: list[dict], base_name: str) -> list[dict]:
    """Return `.partNNN` assets for `base_name` only when `<base_name>.manifest.json` is absent
    (i.e. an interrupted mid-split upload that never committed its manifest)."""
    uploaded_manifests = {
        a.get("name") for a in release_assets
        if a.get("state") == "uploaded" and str(a.get("name", "")).endswith(".manifest.json")
    }
    if f"{base_name}.manifest.json" in uploaded_manifests:
        return []
    prefix = f"{base_name}.part"
    return [a for a in release_assets if str(a.get("name", "")).startswith(prefix)]


# ---- deletion guard ----

def may_delete_release(release: dict, job: dict | None, known_jobs: dict) -> bool:
    if not job or job.get("job_id") not in known_jobs:
        return False
    tag = release.get("tag_name", "")
    if not TAG_RE.match(tag) or tag != f"job-{job['job_id']}":
        return False
    return release.get("id") == job.get("release_id")


# ---- CAS state with leases ----

class CASConflict(Exception):
    pass


class StateStore:
    """File-backed stand-in for the state/<id>.json in git; `version` acts as the commit SHA/ETag."""

    def __init__(self, path: Path):
        self.path = path

    def read(self) -> dict:
        for p in (self.path, self.path.with_suffix(".prev")):
            try:
                d = json.loads(p.read_text())
                if not isinstance(d, dict) or "version" not in d:
                    continue
                d["_src"] = p.name
                return d
            except Exception:
                continue
        raise FileNotFoundError("no valid checkpoint")

    def write(self, new: dict, expect_version: int | None) -> dict:
        cur = None
        try:
            cur = self.read()
        except FileNotFoundError:
            pass
        if (cur["version"] if cur else None) != expect_version:
            raise CASConflict("version changed")
        new = {k: v for k, v in new.items() if k != "_src"}
        new["version"] = (expect_version or 0) + 1
        if self.path.exists():
            os.replace(self.path, self.path.with_suffix(".prev"))
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(new))
        os.replace(tmp, self.path)
        if self.read()["version"] != new["version"]:
            raise CASConflict("verify failed")
        return new


def lease_expired(state: dict, now: float | None = None) -> bool:
    return (time.time() if now is None else now) >= state.get("lease_expiry", 0)


def take_lease(store: StateStore, runner_id: str, ttl: float = 300, now: float | None = None) -> dict:
    now = time.time() if now is None else now
    st = store.read()
    if st.get("lease_owner") not in (None, runner_id) and not lease_expired(st, now):
        raise CASConflict("lease held")
    st.update(lease_owner=runner_id, lease_expiry=now + ttl, heartbeat=now)
    return store.write(st, st["version"])


def heartbeat(store: StateStore, runner_id: str, ttl: float = 300, now: float | None = None) -> dict:
    now = time.time() if now is None else now
    st = store.read()
    if st.get("lease_owner") != runner_id:
        raise CASConflict("lease lost")
    st.update(lease_expiry=now + ttl, heartbeat=now)
    return store.write(st, st["version"])


def release_lease(
    store: StateStore,
    runner_id: str,
    *,
    status: str = "done",
    reason: str | None = None,
) -> dict:
    st = store.read()
    if st.get("lease_owner") not in (None, runner_id):
        raise CASConflict("lease lost")
    st["status"] = status
    st["lease_owner"] = None
    st["lease_expiry"] = 0
    if reason is not None:
        st["reason"] = reason
    return store.write(st, st["version"])


TASK_STATES = ("pending", "claimed", "uploading", "uploaded", "verified", "done", "failed")
_ALLOWED = {
    "pending": {"claimed", "done"},
    "claimed": {"uploading", "pending", "failed", "done"},
    "uploading": {"uploaded", "pending", "failed"},
    "uploaded": {"verified", "pending"},
    "verified": {"done", "pending"},
    "done": set(),
    "failed": {"pending", "claimed"},
}


def transition(store: StateStore, task_id: str, new: str, runner_id: str, now: float | None = None) -> dict:
    now = time.time() if now is None else now
    st = store.read()
    tasks = st.setdefault("tasks", {})
    t = tasks.setdefault(task_id, {"status": "pending"})
    if new not in _ALLOWED[t["status"]]:
        raise CASConflict(f"illegal {t['status']}->{new}")
    if t["status"] == "claimed" and t.get("owner") != runner_id and now < t.get("lease_expiry", 0):
        raise CASConflict("task claimed by another runner")
    t.update(status=new, owner=runner_id, lease_expiry=now + 300)
    return store.write(st, st["version"])


def claim_task(store: StateStore, task_id: str, runner_id: str, now: float | None = None) -> dict:
    now = time.time() if now is None else now
    st = store.read()
    tasks = st.setdefault("tasks", {})
    t = tasks.setdefault(task_id, {"status": "pending"})
    if t["status"] == "claimed" and now < t.get("lease_expiry", 0) and t.get("owner") != runner_id:
        raise CASConflict("task claimed")
    if t["status"] in ("done", "verified"):
        raise CASConflict("already complete")
    t.update(status="claimed", owner=runner_id, lease_expiry=now + 300)
    return store.write(st, st["version"])


# ---- handover decisions ----

def should_handover(start: float, now: float, budget_s: float = 5 * 3600) -> bool:
    return now - start >= budget_s


def handover_allowed(state: dict, max_generation: int = 20) -> tuple[bool, str]:
    g = state.get("handover_generation", 0)
    if g >= max_generation:
        return False, "max generation reached"
    if g > 0 and state.get("progress", 0) <= state.get("progress_at_last_handover", -1):
        return False, "previous generation made no progress"
    return True, "ok"


def backoff(attempt: int, base: float = 15, cap: float = 900) -> float:
    return min(cap, base * 2**attempt)


def sweeper_candidates(states: list[dict], now: float | None = None) -> list[str]:
    now = time.time() if now is None else now
    return [
        s["job_id"]
        for s in states
        if s.get("status") not in ("done", "failed", "cancelled", "needs_attention") and lease_expired(s, now)
    ]


def prepare_handover(store: StateStore, runner_id: str, handover_id: str) -> dict:
    st = store.read()
    ok, why = handover_allowed(st)
    if not ok:
        st.update(status="needs_attention", reason=why, lease_owner=None, lease_expiry=0)
        return store.write(st, st["version"])
    st.update(
        handover_generation=st.get("handover_generation", 0) + 1,
        handover_id=handover_id,
        progress_at_last_handover=st.get("progress", 0),
        lease_owner=None,
        lease_expiry=0,
    )
    return store.write(st, st["version"])


# ---- remote state (state/<job>.json in the private repo) with real compare-and-swap ----

class GhContentsStore(StateStore):
    """State file in a GitHub repo via the contents API. CAS = the blob sha sent with PUT
    (a stale sha returns 409/422 -> CASConflict). `gh(args, input_bytes)` is injected so this
    is testable offline. Keeps state/<id>.prev.json as the previous checkpoint."""

    def __init__(self, gh, repo: str, job_id: str):
        self.gh, self.repo, self.job_id = gh, repo, job_id
        self.path_main = f"state/{job_id}.json"
        self.path_prev = f"state/{job_id}.prev.json"
        self._sha: dict[str, str] = {}

    def _get(self, path: str) -> dict:
        out = self.gh(["api", "-H", "Cache-Control: no-cache", f"repos/{self.repo}/contents/{path}"])
        meta = json.loads(out)
        self._sha[path] = meta["sha"]
        d = json.loads(base64.b64decode(meta["content"]).decode())
        if not isinstance(d, dict) or "version" not in d:
            raise ValueError("invalid checkpoint payload")
        return d

    def read(self) -> dict:
        last = None
        for path in (self.path_main, self.path_prev):
            try:
                d = self._get(path)
                d["_src"] = path
                return d
            except Exception as e:
                last = e
        raise FileNotFoundError(f"no valid checkpoint: {type(last).__name__}")

    def _put(self, path: str, doc: dict, sha: str | None):
        body = {"message": "state", "content": base64.b64encode(json.dumps(doc).encode()).decode()}
        if sha:
            body["sha"] = sha
        try:
            self.gh(
                ["api", "--method", "PUT", f"repos/{self.repo}/contents/{path}", "--input", "-"],
                json.dumps(body).encode(),
            )
        except RuntimeError as e:
            raise CASConflict(f"put failed: {e}")

    def write(self, new: dict, expect_version: int | None) -> dict:
        cur = None
        main_corrupt = False
        try:
            cur = self._get(self.path_main)
        except RuntimeError:
            cur = None  # absent (404)
        except (ValueError, json.JSONDecodeError, UnicodeDecodeError):
            main_corrupt = True  # _sha[path_main] captured before payload decode failed
        if cur is not None:
            if cur["version"] != expect_version:
                raise CASConflict("version changed")
        elif expect_version is not None:
            # Recover if path_main was corrupt/missing while .prev.json holds expect_version
            try:
                prev = self._get(self.path_prev)
            except Exception:
                prev = None
            if prev is None or prev.get("version") != expect_version:
                raise CASConflict("version changed")
        elif not main_corrupt:
            # Neither valid nor corrupt path_main should have an unknown stale sha
            pass
        new = {k: v for k, v in new.items() if k != "_src"}
        new["version"] = (expect_version or 0) + 1
        if cur:
            try:
                try:
                    self._get(self.path_prev)
                except Exception:
                    pass
                prev_sha = self._sha.get(self.path_prev)
                self._put(self.path_prev, cur, prev_sha)
            except CASConflict:
                pass
        self._put(self.path_main, new, self._sha.get(self.path_main))
        if self._get(self.path_main)["version"] != new["version"]:
            raise CASConflict("verify failed")
        return new


def rebuild_state_from_release(job_id: str, release_assets: list[dict]) -> dict:
    """Last-resort recovery: derive a ledger from uploaded release assets when both checkpoints are lost."""
    uploaded = [a for a in release_assets if a.get("state") == "uploaded" and a.get("name")]
    manifests = {a["name"]: a for a in uploaded if a["name"].endswith(".manifest.json")}
    manifest_bases = {name[:-len(".manifest.json")] for name in manifests}
    ledger = []
    tasks = {}
    for a in uploaded:
        name = a["name"]
        if name.endswith(".uploading") or name.endswith(".torrent"):
            continue
        m_part = PART_NAME_RE.match(name)
        if m_part:
            base = m_part.group(1)
            if base in manifest_bases:
                continue  # covered by its manifest entry below
        if name.endswith(".manifest.json"):
            base = name[:-len(".manifest.json")]
            parts = sorted(
                [p for p in uploaded if p["name"].startswith(f"{base}.part")],
                key=lambda x: x["name"],
            )
            fkey = Path(base).stem
            ledger.append({
                "job_id": job_id,
                "source_file_id": fkey,
                "asset": name,
                "assets": [p["name"] for p in parts] + [name],
                "size": sum(p.get("size", 0) for p in parts),
                "sha256": None,
                "manifest_asset": name,
                "status": "verified",
            })
            if re.fullmatch(r"file\d+-\d+", fkey):
                tasks[fkey] = {"status": "done"}
            continue
        fkey = Path(name).stem
        ledger.append({
            "job_id": job_id,
            "source_file_id": fkey,
            "asset": name,
            "assets": [name],
            "size": a.get("size"),
            "sha256": (a.get("digest") or "").removeprefix("sha256:") or None,
            "manifest_asset": None,
            "status": "verified",
        })
        if re.fullmatch(r"file\d+-\d+", fkey):
            tasks[fkey] = {"status": "done"}
    return {
        "job_id": job_id,
        "version": 0,
        "status": "running",
        "handover_generation": 0,
        "progress": len(ledger),
        "ledger": ledger,
        "tasks": tasks,
        "lease_owner": None,
        "lease_expiry": 0,
        "rebuilt": bool(ledger),
    }
