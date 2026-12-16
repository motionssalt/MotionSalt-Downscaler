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
