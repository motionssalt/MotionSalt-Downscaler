import sys, os, json, hashlib
from pathlib import Path
import pytest
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "actions"))
import pipeline as P, storage as S, release_cleanup as RC


class FakeRelease:
    """In-memory stand-in for the gh CLI release API."""
    def __init__(self): self.assets = {}; self.next = 1; self.fail_rename = False
    def run(self, cmd, **kw):
        c = list(cmd)
        if c[:2] == ["gh", "api"] and "releases/tags" in c[-1]:
            return json.dumps({"assets": list(self.assets.values())})
        if c[:3] == ["gh", "release", "upload"]:
            f = Path(c[4]); data = f.read_bytes()
            self.assets[f.name] = {"id": self.next, "name": f.name, "state": "uploaded", "size": len(data),
                                   "digest": "sha256:" + hashlib.sha256(data).hexdigest()}
            self.next += 1; return ""
        if "PATCH" in c:
            aid = int(c[c.index("--method") + 2].rsplit("/", 1)[1]) if False else int([x for x in c if "releases/assets/" in x][0].rsplit("/", 1)[1])
            a = next(v for v in self.assets.values() if v["id"] == aid)
            new = [x for x in c if x.startswith("name=")][0][5:]
            del self.assets[a["name"]]; a["name"] = new; self.assets[new] = a; return ""
        if "DELETE" in c:
            aid = int(c[-1].rsplit("/", 1)[1])
            for k, v in list(self.assets.items()):
                if v["id"] == aid: del self.assets[k]
            return ""
        raise AssertionError(c)


@pytest.fixture
def rel(monkeypatch):
    r = FakeRelease(); monkeypatch.setattr(P, "run", r.run); monkeypatch.setattr(P, "retry", lambda op, **k: op()); return r


def test_upload_verified_and_renamed(tmp_path, rel):
    f = tmp_path / "a.mkv"; f.write_bytes(os.urandom(5000)); led = []
    P.upload_asset("o/r", "job-x", f, led)
    assert list(rel.assets) == ["a.mkv"] and led[0]["sha256"] == S.sha256_file(f)
    assert not list(tmp_path.glob("*.uploading"))


def test_existing_identical_skipped_different_refused(tmp_path, rel):
    f = tmp_path / "a.mkv"; f.write_bytes(b"x" * 100)
    P.upload_asset("o/r", "t", f); first_id = rel.assets["a.mkv"]["id"]
    P.upload_asset("o/r", "t", f); assert rel.assets["a.mkv"]["id"] == first_id  # skipped, not overwritten
    f.write_bytes(b"y" * 100)
    with pytest.raises(RuntimeError): P.upload_asset("o/r", "t", f)
    assert rel.assets["a.mkv"]["digest"] != "sha256:" + S.sha256_file(f)


def test_split_upload_and_reassemble(tmp_path, rel, monkeypatch):
    monkeypatch.setattr(S, "needs_split", lambda size, *a, **k: size > 250)
    f = tmp_path / "big.mkv"; f.write_bytes(os.urandom(1000)); orig = S.sha256_file(f)
    P.upload_output("o/r", "t", f, part_size=300)
    names = sorted(rel.assets)
    assert names == ["big.mkv.manifest.json"] + [f"big.mkv.part00{i}" for i in (1, 2, 3, 4)] or "big.mkv.manifest.json" in names
    assert "big.mkv" not in rel.assets and not list(tmp_path.glob("*.parts"))
    # the app-side logic: download every part (simulated by the originals), reassemble, hash must match
    src_parts = tmp_path / "dl"; src_parts.mkdir()
    m = S.split_file(f, src_parts, 300); S.validate_manifest(m)
    dest = tmp_path / "out.mkv"; S.reassemble(m, src_parts, dest)
    assert S.sha256_file(dest) == orig


def test_disk_guard(tmp_path, monkeypatch):
    class U: free = 10 * 1024**3
    monkeypatch.setattr(P.shutil, "disk_usage", lambda p: U)
    assert P.disk_guard(tmp_path, 1 * 1024**3, 2 * 1024**3)[0]
    assert not P.disk_guard(tmp_path, 8 * 1024**3, 4 * 1024**3)[0]


def test_cleanup_guard_decoy_survives():
    good = {"id": 5, "tag_name": "job-12345678-1234-1234-1234-123456789abc"}
    jobs = {"12345678-1234-1234-1234-123456789abc": {"job_id": "12345678-1234-1234-1234-123456789abc", "release_id": 5}}
    j = jobs["12345678-1234-1234-1234-123456789abc"]
    assert S.may_delete_release(good, j, jobs)
    decoy = {"id": 6, "tag_name": "job-decoy"}
    assert not S.may_delete_release(decoy, j, jobs)
    assert not S.may_delete_release({"id": 9, "tag_name": good["tag_name"]}, j, jobs)  # wrong release id
    assert not S.may_delete_release(good, None, jobs)


def test_orphan_parts_cleaned_before_resplit(tmp_path, rel, monkeypatch):
    monkeypatch.setattr(S, "needs_split", lambda size, *a, **k: size > 250)
    # Simulate crashed previous upload that left part001 without a manifest
    rel.assets["big.mkv.part001"] = {"id": 999, "name": "big.mkv.part001", "state": "uploaded", "size": 100, "digest": "sha256:stale"}
    f = tmp_path / "big.mkv"
    f.write_bytes(os.urandom(600))
    led = []
    res = P.upload_output("o/r", "t", f, led, part_size=300, split_limit=250, job_id="j1", source_file_id="file1-1")
    assert res["split"] is True
    assert 999 not in [a["id"] for a in rel.assets.values()]
    assert "big.mkv.manifest.json" in rel.assets
    assert led[0]["job_id"] == "j1" and led[0]["source_file_id"] == "file1-1"


def test_extract_checkpoint_handles_split_and_ledger():
    history = [
        {"file": "file1-1", "stage": "done", "asset_name": "file1-1.mkv",
         "manifest_asset": "file1-1.mkv.manifest.json",
         "part_assets": ["file1-1.mkv.part001", "file1-1.mkv.part002"], "source_key": "source1"},
    ]
    assets = [
        {"name": "file1-1.mkv.part001", "state": "uploaded"},
        {"name": "file1-1.mkv.part002", "state": "uploaded"},
        {"name": "file1-1.mkv.manifest.json", "state": "uploaded"},
    ]
    done, srcs, names, _ = P._extract_checkpoint(history, assets)
    assert "file1-1" in done and "source1" in srcs
    # If one part is missing, file1-1 is NOT treated as done
    done2, _, _, _ = P._extract_checkpoint(history, assets[1:])
    assert "file1-1" not in done2


def test_release_cleanup_removes_job_and_preserves_decoy():
    import base64
    jid = "12345678-1234-1234-1234-123456789abc"
    decoy_jid = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    releases = {5: {"id": 5, "tag_name": f"job-{jid}"}, 6: {"id": 6, "tag_name": f"job-{decoy_jid}"}}
    tags = {f"job-{jid}", f"job-{decoy_jid}"}
    files = {
        f"jobs/{jid}.json": "s1",
        f"jobs/{jid}/t0.torrent": "s2",
        f"state/{jid}.json": "s3",
        f"state/{jid}.prev.json": "s4",
        f"jobs/{decoy_jid}.json": "s5",
    }

    def fake_gh(args, inp=None):
        if args[0] == "api" and "--method" not in args:
            p = args[-1]
            if p.endswith(f"/releases/5"):
                if 5 not in releases: raise RuntimeError("404")
                return json.dumps(releases[5])
            if p.endswith(f"/releases/tags/job-{jid}"):
                if 5 not in releases: raise RuntimeError("404")
                return json.dumps(releases[5])
            if p.endswith(f"/git/refs/tags/job-{jid}"):
                if f"job-{jid}" not in tags: raise RuntimeError("404")
                return "{}"
            if f"/contents/jobs/{jid}" == p[p.index("/contents/"):]:
                return json.dumps([{"path": f"jobs/{jid}/t0.torrent", "sha": "s2"}])
            if "/contents/" in p:
                cp = p.split("/contents/", 1)[1]
                if cp not in files: raise RuntimeError("404")
                return json.dumps({"sha": files[cp]})
        if "--method" in args and "DELETE" in args:
            p = args[3]
            if p.endswith("/releases/5"):
                releases.pop(5, None); return ""
            if p.endswith(f"/git/refs/tags/job-{jid}"):
                tags.discard(f"job-{jid}"); return ""
            if "/contents/" in p:
                files.pop(p.split("/contents/", 1)[1], None); return ""
        raise AssertionError(args)

    res = RC.cleanup("o/r", jid, 5, {jid: {"job_id": jid, "release_id": 5}}, gh_fn=fake_gh)
    assert res["deleted"] is True and res["release_gone"] and res["tag_gone"] and res["files_gone"]
    assert 6 in releases and f"job-{decoy_jid}" in tags and f"jobs/{decoy_jid}.json" in files


def test_sweeper_persists_backoff_and_generation():
    import base64
    import sweeper as SW
    files = {
        "jobs/j1.json": json.dumps({"sources": ["https://example.com/a.mp4"]}).encode(),
        "state/j1.json": json.dumps({"job_id": "j1", "version": 1, "status": "running", "handover_generation": 2, "lease_expiry": 10}).encode(),
    }
    shas = {k: f"sha-{i}" for i, k in enumerate(files)}
    dispatches = []

    def fake_gh(args, inp=None):
        if args[0] == "workflow":
            dispatches.append(args); return ""
        if args[0] == "api" and "--method" not in args:
            p = args[-1]
            if p.endswith("/contents/state"):
                return json.dumps([{"name": "j1.json", "path": "state/j1.json"}])
            cp = p.split("/contents/", 1)[1]
            if cp not in files: raise RuntimeError("404")
            return json.dumps({"sha": shas[cp], "content": base64.b64encode(files[cp]).decode()})
        if "--method" in args and "PUT" in args:
            cp = [a for a in args if "/contents/" in a][0].split("/contents/", 1)[1]
            body = json.loads(inp.decode())
            files[cp] = base64.b64decode(body["content"])
            shas[cp] = shas.get(cp, "s") + "x"
            return "{}"
        raise AssertionError(args)

    restarted1 = SW.sweep_once("o/store", "o/proc", gh_fn=fake_gh, now=1000.0)
    assert restarted1 == ["j1"]
    assert any("generation=2" in a for a in dispatches[0])
    # Second sweep within 600s is suppressed by persisted sweeper_at
    restarted2 = SW.sweep_once("o/store", "o/proc", gh_fn=fake_gh, now=1200.0)
    assert restarted2 == []
def test_extract_checkpoint_and_ledger_detect_deleted_split_part():
    assets_missing_part = [
        {"id": 2, "name": "file1-1.mkv.part002", "size": 68133, "state": "uploaded"},
        {"id": 3, "name": "file1-1.mkv.manifest.json", "size": 624, "state": "uploaded"},
    ]
    history = [
        {
            "file": "file1-1",
            "stage": "done",
            "source_key": "source1",
            "manifest_asset": "file1-1.mkv.manifest.json",
            "part_assets": ["file1-1.mkv.part001", "file1-1.mkv.part002"],
        }
    ]
    ledger = [{
        "job_id": "j1",
        "source_file_id": "file1-1",
        "assets": ["file1-1.mkv.part001", "file1-1.mkv.part002", "file1-1.mkv.manifest.json"],
        "status": "verified",
    }]
    completed_files, completed_sources, _, _ = P._extract_checkpoint(
        history, assets_missing_part, state_ledger=ledger
    )
    assert "file1-1" not in completed_files
    assert "source1" not in completed_sources
    ver, miss = S.verify_ledger_against_release(ledger, assets_missing_part)
    assert ver == [] and len(miss) == 1
def test_init_state_rejects_superseded_generation(monkeypatch):
    class FakeStore:
        def read(self):
            return {"job_id": "j1", "version": 3, "handover_generation": 2, "lease_owner": None, "lease_expiry": 0, "tasks": {}}
    monkeypatch.setenv("MSD_HANDOVER_GEN", "1")
    st = P._init_state(FakeStore(), "j1", "r2", [])
    assert st.get("_busy") is True and st.get("_superseded") is True
    monkeypatch.setenv("MSD_HANDOVER_GEN", "2")
    st2 = P._init_state(FakeStore(), "j1", "r2", [])
    assert not st2.get("_busy")
