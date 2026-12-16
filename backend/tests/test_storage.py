import sys, os, json, pytest
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "actions"))
import storage as S

def mk(tmp, size):
    p = tmp / "movie.mkv"; p.write_bytes(os.urandom(size)); return p

@pytest.mark.parametrize("size,ps,nparts", [(0,100,0),(1,100,1),(99,100,1),(100,100,1),(101,100,2),(250,100,3)])
def test_split_roundtrip(tmp_path, size, ps, nparts):
    src = mk(tmp_path, size); out = tmp_path/"o"
    m = S.split_file(src, out, ps); assert len(m["parts"]) == nparts
    if nparts == 0: return
    S.validate_manifest(m)
    dest = tmp_path/"r.mkv"; S.reassemble(m, out, dest)
    assert S.sha256_file(dest) == S.sha256_file(src) and not list(out.glob("*.part*"))

def test_limit_boundaries():
    lim = S.ASSET_LIMIT - S.SAFETY_MARGIN
    assert not S.needs_split(lim) and S.needs_split(lim+1)

def test_missing_and_corrupt_part(tmp_path):
    src = mk(tmp_path, 250); out = tmp_path/"o"; m = S.split_file(src, out, 100)
    (out/m["parts"][1]["name"]).write_bytes(b"x"*100)
    with pytest.raises(ValueError): S.reassemble(m, out, tmp_path/"r")
    (out/m["parts"][2]["name"]).unlink()
    with pytest.raises(FileNotFoundError, match="part003"): S.reassemble(m, out, tmp_path/"r")

def test_manifest_validation():
    with pytest.raises(ValueError): S.validate_manifest({"original_name":"a"})
    with pytest.raises(ValueError): S.validate_manifest({"original_name":"a","original_size":2,"original_sha256":"x",
        "parts":[{"name":"a.part002","size":2,"sha256":"y"}]})

def test_verify_upload(tmp_path):
    p = mk(tmp_path, 10); h = S.sha256_file(p)
    a = {"state":"uploaded","size":10}
    assert S.verify_upload(a, p, h)
    assert not S.verify_upload(a, p, "bad") and not S.verify_upload({"state":"starter","size":10}, p, h)
    assert not S.verify_upload({"state":"uploaded","size":9}, p, h) and not S.verify_upload(None, p, h)

def test_disk_guard():
    assert S.disk_ok(10**10, 10**9, 10**9, True) and not S.disk_ok(10**9, 10**9, 10**9, False)

def test_delete_guard_decoy():
    jid = "123e4567-e89b-12d3-a456-426614174000"; job = {"job_id": jid, "release_id": 5}
    rel = {"id": 5, "tag_name": f"job-{jid}"}
    assert S.may_delete_release(rel, job, {jid: job})
    assert not S.may_delete_release({"id": 6, "tag_name": f"job-{jid}"}, job, {jid: job})       # wrong id
    assert not S.may_delete_release({"id": 5, "tag_name": "latest"}, job, {jid: job})           # decoy name
    assert not S.may_delete_release(rel, job, {})                                              # not owned
    assert not S.may_delete_release(rel, None, {jid: job})

def store(tmp, **kw):
    s = S.StateStore(tmp/"j.json"); s.write({"job_id":"j","status":"running","tasks":{"t":{"status":"pending"}},**kw}, None); return s

def test_cas_conflict_and_fallback(tmp_path):
    s = store(tmp_path); st = s.read()
    s.write(st, st["version"])
    with pytest.raises(S.CASConflict): s.write(st, st["version"])  # stale
    s.path.write_text("{corrupt")                                    # corrupt latest -> previous
    assert s.read()["_src"] == "j.prev"

def test_lease_and_takeover(tmp_path):
    s = store(tmp_path); S.take_lease(s, "A", 100, now=1000)
    with pytest.raises(S.CASConflict): S.take_lease(s, "B", 100, now=1050)
    assert S.take_lease(s, "B", 100, now=1101)["lease_owner"] == "B"
    with pytest.raises(S.CASConflict): S.heartbeat(s, "A", now=1102)

def test_task_claim_race(tmp_path):
    s = store(tmp_path); S.claim_task(s, "t", "A", now=0)
    with pytest.raises(S.CASConflict): S.claim_task(s, "t", "B", now=10)
    S.claim_task(s, "t", "B", now=400)  # expired lease takeover
    for n in ("uploading","uploaded","verified","done"): S.transition(s, "t", n, "B")
    with pytest.raises(S.CASConflict): S.claim_task(s, "t", "C")
    with pytest.raises(S.CASConflict): S.transition(s, "t", "pending", "C")

def test_handover_and_loop_guards(tmp_path):
    assert not S.should_handover(0, 5*3600-1) and S.should_handover(0, 5*3600)
    s = store(tmp_path, progress=3)
    st = S.prepare_handover(s, "A", "h1"); assert st["handover_generation"] == 1 and st["lease_owner"] is None
    st = S.prepare_handover(s, "B", "h2"); assert st["status"] == "needs_attention"   # no progress
    s2 = store(tmp_path/"..", progress=1) if False else None
    ok, _ = S.handover_allowed({"handover_generation": 20}); assert not ok
    assert S.backoff(0) == 15 and S.backoff(20) == 900

def test_sweeper():
    st = [{"job_id":"a","status":"running","lease_expiry":10},{"job_id":"b","status":"running","lease_expiry":10**12},
          {"job_id":"c","status":"done","lease_expiry":0},{"job_id":"d","status":"needs_attention","lease_expiry":0}]
    assert S.sweeper_candidates(st, now=100) == ["a"]


def test_ledger_and_rebuild_with_split():
    st = {}
    S.record_ledger_entry(st, "j1", "file1-1", ["file1-1.mkv.part001", "file1-1.mkv.manifest.json"], 500, "abc", manifest_asset="file1-1.mkv.manifest.json")
    S.record_ledger_entry(st, "j1", "file1-1", ["file1-1.mkv.part001", "file1-1.mkv.manifest.json"], 500, "def", manifest_asset="file1-1.mkv.manifest.json")
    assert len(st["ledger"]) == 1 and st["ledger"][0]["sha256"] == "def"
    assets = [
        {"name": "file1-1.mkv.part001", "state": "uploaded", "size": 500},
        {"name": "file1-1.mkv.manifest.json", "state": "uploaded", "size": 120},
        {"name": "file2-1.mkv", "state": "uploaded", "size": 200, "digest": "sha256:111"},
    ]
    ver, miss = S.verify_ledger_against_release(st["ledger"], assets)
    assert len(ver) == 1 and miss == []
    rebuilt = S.rebuild_state_from_release("j1", assets)
    assert rebuilt["tasks"]["file1-1"]["status"] == "done"
    assert rebuilt["tasks"]["file2-1"]["status"] == "done"
    assert len(rebuilt["ledger"]) == 2


def test_orphan_split_parts():
    incomplete = [
        {"id": 1, "name": "big.mkv.part001", "state": "uploaded"},
        {"id": 2, "name": "other.mkv.part001", "state": "uploaded"},
        {"id": 3, "name": "other.mkv.manifest.json", "state": "uploaded"},
    ]
    assert [a["id"] for a in S.orphan_split_parts(incomplete, "big.mkv")] == [1]
    assert S.orphan_split_parts(incomplete, "other.mkv") == []


def test_gh_contents_store_cas_and_fallback():
    import base64
    files = {}
    shas = {}
    seq = [0]

    def fake_gh(args, inp=None):
        if args[0] == "api" and "--method" not in args:
            path = args[-1].split("/contents/", 1)[1]
            if path not in files:
                raise RuntimeError("404")
            return json.dumps({"sha": shas[path], "content": base64.b64encode(files[path]).decode()})
        if "--method" in args and "PUT" in args:
            path = [a for a in args if "/contents/" in a][0].split("/contents/", 1)[1]
            body = json.loads(inp.decode())
            if path in files and body.get("sha") != shas[path]:
                raise RuntimeError("409 conflict")
            seq[0] += 1
            files[path] = base64.b64decode(body["content"])
            shas[path] = f"sha-{seq[0]}"
            return "{}"
        raise AssertionError(args)

    store = S.GhContentsStore(fake_gh, "o/r", "job-1")
    st1 = store.write({"job_id": "job-1", "status": "running", "tasks": {}}, None)
    assert st1["version"] == 1
    st2 = store.write({**st1, "progress": 1}, 1)
    assert st2["version"] == 2
    assert "state/job-1.prev.json" in files
    # Corrupt main checkpoint -> falls back to .prev.json and repairs main on write!
    files["state/job-1.json"] = b"{corrupt"
    fell_back = store.read()
    assert fell_back["version"] == 1 and fell_back["_src"] == "state/job-1.prev.json"
    repaired = store.write({**fell_back, "progress": 2}, 1)
    assert repaired["version"] == 2 and store.read()["progress"] == 2
    # Corrupt both -> raises FileNotFoundError, rebuilds (version=None) and overwrites corrupt main cleanly
    files["state/job-1.json"] = b"{corrupt"
    files["state/job-1.prev.json"] = b"{also-corrupt"
    with pytest.raises(FileNotFoundError):
        store.read()
    rebuilt_ok = store.write({"job_id": "job-1", "status": "running", "tasks": {}}, None)
    assert rebuilt_ok["version"] == 1
    claimed = S.claim_task(store, "file2-1", "r1")
    assert claimed["version"] == 2 and claimed["tasks"]["file2-1"]["status"] == "claimed"
    assert json.loads(files["state/job-1.prev.json"])["version"] == 1


def test_release_lease(tmp_path):
    s = store(tmp_path)
    S.take_lease(s, "r1", 100, now=10)
    with pytest.raises(S.CASConflict):
        S.release_lease(s, "r2", status="done")
    done = S.release_lease(s, "r1", status="done")
    assert done["status"] == "done" and done["lease_owner"] is None and done["lease_expiry"] == 0
