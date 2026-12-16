import json
import threading
import time
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

from msd import package
from msd.manifest import Manifest, key_for


class FakeGoFile(BaseHTTPRequestHandler):
    fail_names: set = set()
    seen: list = []

    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        name = body.split(b'filename="')[1].split(b'"')[0].decode()
        type(self).seen.append((name, self.headers.get("Authorization"), b'name="folderId"' in body))
        bad = name in type(self).fail_names
        out = json.dumps({"status": "error"} if bad else {"status": "ok", "data": {
            "downloadPage": "https://gofile.example/d/abc", "guestToken": "guest", "parentFolder": "f1"}}).encode()
        self.send_response(500 if bad else 200)
        self.send_header("Content-Length", str(len(out)))
        self.end_headers()
        self.wfile.write(out)

    def log_message(self, *a):
        pass


@pytest.fixture
def gofile(monkeypatch):
    FakeGoFile.fail_names, FakeGoFile.seen = set(), []
    s = ThreadingHTTPServer(("127.0.0.1", 0), FakeGoFile)
    threading.Thread(target=s.serve_forever, daemon=True).start()
    monkeypatch.setattr(package, "UPLOAD_URL", f"http://127.0.0.1:{s.server_port}/uploadfile")
    yield FakeGoFile
    s.shutdown()


@pytest.fixture
def job(ctx):
    root = ctx.jobs.root / "j1" / "outputs"
    (root / "Season 1").mkdir(parents=True)
    (root / "Season 1" / "Ep 01.mkv").write_bytes(bytes(range(256)) * 10000)
    (root / "Season 1" / "Ep 01.en.srt").write_text("1\n")
    ctx.jobs.jobs["j1"] = {"id": "j1", "state": "completed", "_out_root": str(root), "summary": {}}
    return root


def wait(mgr, pid):
    for _ in range(600):
        t = mgr.get(pid)
        if t["state"] not in ("queued", "running"):
            return t
        time.sleep(0.02)
    raise AssertionError(t)


def manager(ctx):
    m = package.PackageManager(ctx)
    m.retry_wait_s = 0.01
    return m


def test_zip_keeps_structure_and_is_listed_separately(ctx, client, job):
    m = manager(ctx)
    t = wait(m, m.create("j1", True, False)["id"])
    assert t["state"] == "completed" and t["file_count"] == 2
    z = job / "_packages" / "MotionSalt-j1.zip"
    with zipfile.ZipFile(z) as f:
        assert sorted(f.namelist()) == ["Season 1/Ep 01.en.srt", "Season 1/Ep 01.mkv"]
        assert f.testzip() is None
    normal = client.get("/api/v1/files/j1").json()["files"]
    packed = client.get("/api/v1/files/j1?package=true").json()["files"]
    assert len(normal) == 2 and [p["filename"] for p in packed] == [z.name]


def test_split_parts_rejoin_byte_identical(tmp_path):
    src = tmp_path / "a.zip"
    src.write_bytes(bytes(range(256)) * 5000)
    parts = package.split_file(src, 500_000, tmp_path / "parts")
    assert [p.name for p in parts] == ["a.zip.001", "a.zip.002", "a.zip.003", "a.zip.README.txt"]
    assert b"".join(p.read_bytes() for p in parts[:-1]) == src.read_bytes()
    assert package.split_file(src, 10**9, tmp_path / "x") == [src]


def test_upload_reuses_guest_folder_and_reports_only_returned_links(ctx, job, gofile):
    m = manager(ctx)
    t = wait(m, m.create("j1", False, True, part_mb=1)["id"])
    assert t["state"] == "completed" and t["links"] == ["https://gofile.example/d/abc"]
    names = [s[0] for s in gofile.seen]
    assert "Ep 01.mkv.001" in names and "Ep 01.mkv.README.txt" in names
    assert gofile.seen[0][1] is None and gofile.seen[1][1] == "Bearer guest" and gofile.seen[1][2]
    assert (job / "Season 1" / "Ep 01.mkv").exists()


def test_failed_part_is_shown_then_retried_alone(ctx, job, gofile):
    gofile.fail_names = {"Ep 01.mkv"}
    m = manager(ctx)
    pid = m.create("j1", False, True)["id"]
    t = wait(m, pid)
    bad = [p for p in t["parts"] if p["status"] == "failed"]
    assert t["state"] == "partial" and [p["name"] for p in bad] == ["Ep 01.mkv"] and bad[0]["link"] is None
    assert sum(1 for s in gofile.seen if s[0] == "Ep 01.mkv") == package.RETRIES
    gofile.fail_names, gofile.seen = set(), []
    m.retry(pid)
    assert wait(m, pid)["state"] == "completed"
    assert [s[0] for s in gofile.seen] == ["Ep 01.mkv"]


def test_manifest_skips_finished_work_and_explains_lost_files(tmp_path):
    item = {"filename": "a.mkv", "probe": {"size_bytes": 5, "duration_s": 1.0}}
    cfg = {"crf": 23}
    old, new = tmp_path / "old", tmp_path / "new"
    old.mkdir(), new.mkdir()
    (old / "a.mkv").write_bytes(b"hello")
    m = Manifest(tmp_path / "m.json")
    m.record(key_for(item, cfg), old, ["a.mkv"], {"output_filename": "a.mkv"})
    assert m.reuse(key_for(item, {"crf": 18}), new) == (None, None)
    result, why = m.reuse(key_for(item, cfg), new)
    assert result == {"output_filename": "a.mkv"} and why is None and (new / "a.mkv").read_bytes() == b"hello"
    (old / "a.mkv").unlink()
    result, why = m.reuse(key_for(item, cfg), tmp_path / "new2")
    assert result is None and "no longer on this runtime" in why
