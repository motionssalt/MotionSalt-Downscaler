import functools
import hashlib
import http.server
import json
from pathlib import Path
import shutil
import subprocess
import sys
import threading
import time
import zipfile

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "actions"))
import pipeline


def _bencode(obj) -> bytes:
    if isinstance(obj, int):
        return f"i{obj}e".encode()
    if isinstance(obj, bytes):
        return f"{len(obj)}:".encode() + obj
    if isinstance(obj, str):
        b = obj.encode("utf-8")
        return f"{len(b)}:".encode() + b
    if isinstance(obj, list):
        return b"l" + b"".join(_bencode(x) for x in obj) + b"e"
    if isinstance(obj, dict):
        items = sorted((k.encode("utf-8") if isinstance(k, str) else k, v) for k, v in obj.items())
        return b"d" + b"".join(_bencode(k) + _bencode(v) for k, v in items) + b"e"
    raise TypeError(type(obj))


def _make_sample_mp4(path: Path, *, with_sub: bool = False, duration: float = 2.0, size: str = "640x480"):
    cmd = [
        "ffmpeg", "-nostdin", "-y", "-v", "error",
        "-f", "lavfi", "-i", f"testsrc2=size={size}:rate=12:duration={duration}",
        "-f", "lavfi", "-i", f"sine=frequency=440:duration={duration}",
    ]
    if with_sub:
        srt = path.with_suffix(".fixture.srt")
        srt.write_text("1\n00:00:00,100 --> 00:00:01,500\nSynthetic subtitle\n", encoding="utf-8")
        cmd += ["-i", str(srt), "-c:s", "mov_text"]
    cmd += ["-c:v", "libx264", "-qp", "0", "-c:a", "aac", str(path)]
    subprocess.run(cmd, check=True)


def test_download_encode_upload(tmp_path, monkeypatch):
    src = tmp_path / "in.mp4"
    _make_sample_mp4(src, with_sub=True, duration=2.0, size="640x480")
    handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(tmp_path))
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    monkeypatch.setenv("MSD_ALLOW_PRIVATE", "1")
    events, uploaded = [], []

    def upload(f):
        shutil.copy(f, tmp_path / f.name)
        uploaded.append(f.name)

    url = f"http://127.0.0.1:{server.server_port}/"
    try:
        failed = pipeline.process(
            {"sources": [url + src.name, url + "missing.mp4"], "height": 360, "package": "zip"},
            tmp_path / "work",
            pipeline.Events("t", lambda e: events.append(e[-1])),
            upload,
            asset_downloader=lambda name, dest: shutil.copy(tmp_path / name, dest),
        )
    finally:
        server.shutdown()
        server.server_close()

    done = next(e for e in events if e["file"] == "file1-1" and e["stage"] == "done")
    assert failed == ["file2"] and uploaded == ["file1-1.mkv", "outputs.zip"]
    assert done["final_bytes"] < done["original_bytes"]
    assert done["reduction_pct"] > 0
    assert done["asset_name"] == "file1-1.mkv"
    assert done["display_name"] == "in.mkv"
    assert any(e["stage"] == "downloading" and e.get("percent") == 100 for e in events)
    assert any(e["stage"] == "encoding" and e.get("speed_multiplier", 0) > 0 for e in events)
    assert "missing.mp4" not in json.dumps(events)

    output = tmp_path / "file1-1.mkv"
    with zipfile.ZipFile(tmp_path / "outputs.zip") as archive:
        assert archive.namelist() == [output.name]
        assert archive.read(output.name) == output.read_bytes()
    info = json.loads(subprocess.check_output(["ffprobe", "-v", "error", "-show_streams", "-of", "json", str(output)]))
    assert {s["codec_type"] for s in info["streams"]} == {"video", "audio", "subtitle"}
    assert next(s["height"] for s in info["streams"] if s["codec_type"] == "video") == 360


def test_never_upscales_and_modes():
    assert not any(option.startswith("-filter:v:") for option in pipeline.encode_cmd("a", "b", "balanced", 1080, 480))
    assert "lossless=1" in pipeline.encode_cmd("a", "b", "lossless", None, 480)
    mp4_cmd = pipeline.encode_cmd("a", "b", "visually_lossless", 720, 1080, subtitles=("srt",), container="mp4")
    assert "+faststart" in mp4_cmd and "hvc1" in mp4_cmd and "mov_text" in mp4_cmd
    no_sub_cmd = pipeline.encode_cmd("a", "b", "balanced", None, 720, subtitle_keep="none", audio_mode="aac")
    assert "-map" in no_sub_cmd and "-0:s?" in no_sub_cmd and "aac" in no_sub_cmd


@pytest.mark.parametrize("job", [
    None,
    {"sources": []},
    {"sources": ["file:///tmp/a"]},
    {"sources": ["https://example.invalid/a"], "height": True},
    {"sources": ["https://example.invalid/a"], "mode": "unknown"},
    {"sources": ["https://example.invalid/a"], "action": "exec"},
    {"sources": ["https://example.invalid/a"], "container": "avi"},
    {"sources": ["https://example.invalid/a"], "audio_mode": "flac"},
    {"sources": ["https://example.invalid/a"], "subtitles_when": "never"},
    {"sources": [{"torrent_path": "jobs/../secret.torrent"}]},
    {"sources": [{"torrent_path": "jobs/other/t0.torrent"}]},
    {"sources": [{"torrent_path": "jobs/j1/t0.txt"}]},
    {"sources": [{"torrent_release_tag": "badtag", "torrent_asset": "a.torrent"}]},
    {"sources": [{"url": "magnet:?xt=urn:btih:abc", "select_files": "0"}]},
    {"sources": [{"url": "magnet:?xt=urn:btih:abc", "select_files": "5-2"}]},
])
def test_bad_manifest_rejected(job):
    with pytest.raises(ValueError):
        pipeline.validate_job(job, job_id="j1")


def test_parse_torrent_bytes_and_select_files():
    single = _bencode({"info": {"name": "movie.mkv", "length": 123456}})
    parsed_s = pipeline.parse_torrent_bytes(single)
    assert parsed_s["name"] == "movie.mkv"
    assert parsed_s["files"] == [{"index": 1, "name": "movie.mkv", "path": "movie.mkv", "size": 123456, "is_video": True}]

    multi = _bencode({
        "info": {
            "name.utf-8": "Season 1",
            "files": [
                {"length": 500, "path": ["readme.txt"]},
                {"length": 1000, "path.utf-8": ["Ep", "01 - Pilot.mkv"]},
                {"length": 2000, "path": ["Ep", "02.mp4"]},
            ],
        }
    })
    parsed_m = pipeline.parse_torrent_bytes(multi)
    assert parsed_m["name"] == "Season 1"
    assert [(f["index"], f["name"], f["is_video"]) for f in parsed_m["files"]] == [
        (1, "readme.txt", False),
        (2, "01 - Pilot.mkv", True),
        (3, "02.mp4", True),
    ]
    assert pipeline.normalize_select_files("3, 1-2, 2") == [1, 2, 3]
    assert pipeline.normalize_select_files([4, 1, 2]) == [1, 2, 4]
    assert pipeline.normalize_select_files("") is None


def test_inspect_action_emits_files_and_uploads_metadata(tmp_path):
    torrent_bytes = _bencode({"info": {"name": "clip.mkv", "length": 4096}})
    events, uploaded = [], []

    def loader(src_obj, dest: Path):
        assert src_obj["torrent_path"] == "jobs/j1/t0.torrent"
        dest.write_bytes(torrent_bytes)

    failed = pipeline.process(
        {"action": "inspect", "sources": [{"torrent_path": "jobs/j1/t0.torrent"}]},
        tmp_path / "work",
        pipeline.Events("j1", lambda e: events.append(e[-1])),
        lambda f: uploaded.append(f.name),
        torrent_loader=loader,
        job_id="j1",
    )
    assert failed == []
    assert uploaded == ["meta-1.torrent"]
    insp = next(e for e in events if e["stage"] == "inspected")
    assert insp["torrent_name"] == "clip.mkv"
    assert insp["file_count"] == 1
    assert insp["files"][0]["index"] == 1


def test_resolve_drive_confirm_and_safe_env(monkeypatch):
    html = b'<form action="https://drive.usercontent.google.com/download"><input name="id" value="abc"><input name="confirm" value="t"><input name="uuid" value="u1"></form>'
    resolved = pipeline.resolve_drive_confirm(html, "https://drive.google.com/uc?id=abc")
    assert resolved and "confirm=t" in resolved and "uuid=u1" in resolved

    monkeypatch.setenv("GH_TOKEN", "secret_should_not_leak")
    monkeypatch.setenv("GITHUB_TOKEN", "secret2")
    monkeypatch.setattr(pipeline, "_GH_TOKEN", "secret_mem")
    env = pipeline._safe_media_env()
    assert "GH_TOKEN" not in env and "GITHUB_TOKEN" not in env
    assert "secret" not in json.dumps(env)


def test_checkpoint_resume_and_deadline_continuation(tmp_path, monkeypatch):
    f1 = tmp_path / "a.mp4"
    f2 = tmp_path / "b.mp4"
    _make_sample_mp4(f1, duration=1.0, size="320x240")
    _make_sample_mp4(f2, duration=1.0, size="320x240")
    handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(tmp_path))
    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        monkeypatch.setenv("MSD_ALLOW_PRIVATE", "1")
        url = f"http://127.0.0.1:{server.server_port}/"

        # 1. Resume skipping file1-1, rebuild outputs.zip using asset_downloader for file1-1.mkv
        prior_dir = tmp_path / "prior"
        prior_dir.mkdir()
        (prior_dir / "file1-1.mkv").write_bytes(b"already-encoded-bytes")
        uploaded, events, state = [], [], {}
        failed = pipeline.process(
            {"sources": [url + "a.mp4", url + "b.mp4"], "height": 144, "package": "zip"},
            tmp_path / "work_resume",
            pipeline.Events("r1", lambda e: events.append(e[-1])),
            lambda f: (shutil.copy(f, tmp_path / f.name), uploaded.append(f.name)),
            completed={"file1-1"},
            completed_sources={"source1"},
            existing_assets={"file1-1.mkv"},
            asset_downloader=lambda name, dest: shutil.copy((prior_dir / name) if (prior_dir / name).exists() else (tmp_path / name), dest),
            state=state,
        )
        assert failed == []
        assert state["timed_out"] is False
        assert "file1-1" in state["skipped_files"]
        assert uploaded == ["file2-1.mkv", "outputs.zip"]
        with zipfile.ZipFile(tmp_path / "outputs.zip") as zf:
            assert set(zf.namelist()) == {"file1-1.mkv", "file2-1.mkv"}
            assert zf.read("file1-1.mkv") == b"already-encoded-bytes"

        # 2. Deadline already reached triggers clean pause/continuation with zero failures
        state2, uploaded2 = {}, []
        failed2 = pipeline.process(
            {"sources": [url + "a.mp4"]},
            tmp_path / "work_timeout",
            pipeline.Events("r2", lambda _: None),
            lambda f: uploaded2.append(f.name),
            deadline=time.monotonic() - 1.0,
            state=state2,
        )
        assert failed2 == []
        assert uploaded2 == []
        assert state2["timed_out"] is True
        assert state2["remaining_sources"] == 1
        server.shutdown()


def test_upload_asset_reuses_verified_and_cleans_stale(tmp_path, monkeypatch):
    asset = tmp_path / "file1-1.mkv"
    asset.write_bytes(b"hello-world")
    digest = "sha256:" + hashlib.sha256(b"hello-world").hexdigest()
    calls = []
    release_state = {"assets": [{"id": 99, "name": "file1-1.mkv", "state": "starter", "size": 5}]}

    def fake_run(cmd, **kwargs):
        calls.append(cmd)
        if cmd[:3] == ["gh", "api", "repos/o/r/releases/tags/job-1"]:
            return json.dumps(release_state)
        if cmd[:3] == ["gh", "api", "--method"] and "DELETE" in cmd:
            release_state["assets"] = []
            return ""
        if cmd[:3] == ["gh", "release", "upload"]:
            up_name = Path(cmd[4]).name
            release_state["assets"] = [{"id": 100, "name": up_name, "state": "uploaded", "size": 11, "digest": digest}]
            return ""
        if "--method" in cmd and "PATCH" in cmd:
            new_name = [x[5:] for x in cmd if x.startswith("name=")][0]
            release_state["assets"][0]["name"] = new_name
            return ""
        raise AssertionError(f"unexpected cmd: {cmd}")

    monkeypatch.setattr(pipeline, "run", fake_run)
    pipeline.upload_asset("o/r", "job-1", asset)
    assert any("DELETE" in c and c[-1].endswith("/99") for c in calls)
    assert sum(1 for c in calls if c[:3] == ["gh", "release", "upload"]) == 1

    # Second call reuses matching uploaded asset without uploading again.
    calls.clear()
    pipeline.upload_asset("o/r", "job-1", asset)
    assert sum(1 for c in calls if c[:3] == ["gh", "release", "upload"]) == 0


@pytest.mark.parametrize("subtitle_mode", ["srt", "embed"])
def test_generated_subtitles_in_actions_pipeline(tmp_path, monkeypatch, subtitle_mode):
    from msd.subtitles_ai import validate_srt
    fixture = Path(__file__).parent / "fixtures/speech_en.ogg"
    src = tmp_path / "speech.mkv"
    subprocess.run([
        "ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=320x240:rate=12:duration=4.5",
        "-i", str(fixture), "-c:v", "libx264", "-c:a", "aac", "-shortest", str(src),
    ], check=True)
    handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(tmp_path))
    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        monkeypatch.setenv("MSD_ALLOW_PRIVATE", "1")
        published = tmp_path / "published"
        published.mkdir()
        try:
            failed = pipeline.process(
                {
                    "sources": [f"http://127.0.0.1:{server.server_port}/speech.mkv"],
                    "subtitles": subtitle_mode,
                    "model": "tiny",
                    "language": "en",
                    "height": 144,
                },
                tmp_path / "work",
                pipeline.Events("speech", lambda _: None),
                lambda path: shutil.copy(path, published),
            )
        finally:
            server.shutdown()
    assert failed == []
    out = published / "file1-1.mkv"
    if subtitle_mode == "srt":
        text = (published / "file1-1.srt").read_text(encoding="utf-8")
    else:
        assert not (published / "file1-1.srt").exists()
        text = subprocess.check_output(["ffmpeg", "-v", "error", "-i", str(out), "-map", "0:s:0", "-f", "srt", "-"], text=True)
    assert validate_srt(text)["valid"]
    assert any(word in text.lower() for word in ("hello", "welcome", "testing"))


def test_subtitles_missing_only_skips_when_existing(tmp_path, monkeypatch):
    src = tmp_path / "has_sub.mp4"
    _make_sample_mp4(src, with_sub=True, duration=1.5, size="320x240")
    events, uploaded = [], []
    handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(tmp_path))
    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        monkeypatch.setenv("MSD_ALLOW_PRIVATE", "1")
        try:
            failed = pipeline.process(
                {
                    "sources": [f"http://127.0.0.1:{server.server_port}/has_sub.mp4"],
                    "subtitles": "srt",
                    "subtitles_when": "missing_only",
                    "height": 144,
                },
                tmp_path / "work",
                pipeline.Events("ms", lambda e: events.append(e[-1])),
                lambda f: uploaded.append(f.name),
            )
        finally:
            server.shutdown()
    assert failed == []
    assert uploaded == ["file1-1.mkv"]
    assert not any(e["stage"] == "subtitles" for e in events)


def test_timeline_is_bounded_and_terminal_persistence_required():
    snapshots = []

    def publish(items):
        snapshots.append(items)
        if items[-1]["stage"] == "failed":
            raise RuntimeError("upload failure")

    events = pipeline.Events("safe-id", publish)
    for n in range(215):
        events("file1", "encoding", bytes=n)
    assert len(events.items) == len(snapshots[-1]) == 200
    assert snapshots[-1][0]["bytes"] == 15
    events("file1", "failed")
    with pytest.raises(RuntimeError):
        events("job", "failed")


def test_compact_mode_and_disk_guard_and_mid_step_deadline(tmp_path, monkeypatch):
    src = tmp_path / "sample.mp4"
    _make_sample_mp4(src, duration=1.0, size="320x240")
    cmd = pipeline.encode_cmd(src, tmp_path / "out.mkv", "compact", 480, 720)
    assert "28" in cmd

    handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(tmp_path))
    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        monkeypatch.setenv("MSD_ALLOW_PRIVATE", "1")
        url = f"http://127.0.0.1:{server.server_port}/sample.mp4"
        try:
            # Disk guard refusal records failure without uploading
            class TinyDisk:
                free = 1024
                used = 100
                total = 2000
            monkeypatch.setattr(pipeline.shutil, "disk_usage", lambda _: TinyDisk)
            ev1, up1 = [], []
            failed1 = pipeline.process(
                {"sources": [url]}, tmp_path / "w_disk",
                pipeline.Events("dg", lambda e: ev1.append(e[-1])),
                lambda f: up1.append(f.name),
            )
            assert failed1 == ["file1-1"] and up1 == []
            assert any(e.get("error") == "insufficient_disk_space" for e in ev1)

            # Mid-encode DeadlineReached cleanly pauses (not failed) and drops partial output
            monkeypatch.undo()
            monkeypatch.setenv("MSD_ALLOW_PRIVATE", "1")
            def raise_deadline(*a, **kw):
                raise pipeline.DeadlineReached("time up")
            monkeypatch.setattr(pipeline, "encode_with_progress", raise_deadline)
            ev2, up2, st2 = [], [], {}
            failed2 = pipeline.process(
                {"sources": [url]}, tmp_path / "w_dl",
                pipeline.Events("dl", lambda e: ev2.append(e[-1])),
                lambda f: up2.append(f.name),
                state=st2,
            )
            assert failed2 == [] and up2 == [] and st2["timed_out"] is True
            assert not any(e.get("stage") == "failed" for e in ev2)
        finally:
            server.shutdown()
