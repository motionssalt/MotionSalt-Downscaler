import functools, http.server, json, shutil, subprocess, sys, threading, zipfile
from pathlib import Path

import pytest
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "actions"))
import pipeline

def test_download_encode_upload(tmp_path, monkeypatch):
    src = tmp_path / "in.mp4"
    subtitles = tmp_path / "fixture.srt"
    subtitles.write_text("1\n00:00:00,100 --> 00:00:01,800\nSynthetic subtitle\n", encoding="utf-8")
    subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=640x480:rate=24:duration=2",
                    "-f", "lavfi", "-i", "sine=frequency=440:duration=2", "-i", str(subtitles),
                    "-c:v", "libx264", "-qp", "0", "-c:a", "aac", "-c:s", "mov_text", str(src)], check=True)
    handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(tmp_path))
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    monkeypatch.setenv("MSD_ALLOW_PRIVATE", "1")
    events, uploaded = [], []
    def upload(f):
        shutil.copy(f, tmp_path / f.name); uploaded.append(f.name)
    url = f"http://127.0.0.1:{server.server_port}/"
    try:
        failed = pipeline.process({"sources": [url + src.name, url + "missing.mp4"], "height": 360, "package": "zip"},
                                  tmp_path / "work", pipeline.Events("t", lambda e: events.append(e[-1])), upload)
    finally:
        server.shutdown()
        server.server_close()
    done = next(e for e in events if e["stage"] == "done")
    assert failed == ["file2"] and uploaded == ["file1-1.mkv", "outputs.zip"]
    assert done["final_bytes"] < done["original_bytes"]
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

def test_never_upscales():
    assert not any(option.startswith("-filter:v:") for option in pipeline.encode_cmd("a", "b", "balanced", 1080, 480))
    assert "lossless=1" in pipeline.encode_cmd("a", "b", "lossless", None, 480)


@pytest.mark.parametrize("job", [None, {"sources": []}, {"sources": ["file:///tmp/a"]},
    {"sources": ["https://example.invalid/a"], "height": True},
    {"sources": ["https://example.invalid/a"], "mode": "unknown"}])
def test_bad_manifest_rejected(job):
    with pytest.raises(ValueError):
        pipeline.validate_job(job)


@pytest.mark.parametrize("subtitle_mode", ["srt", "embed"])
def test_generated_subtitles_in_actions_pipeline(tmp_path, monkeypatch, subtitle_mode):
    from msd.subtitles_ai import validate_srt

    fixture = Path(__file__).parent / "fixtures/speech_en.ogg"
    src = tmp_path / "speech.mkv"
    subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=320x240:rate=12:duration=4.5",
                    "-i", str(fixture), "-c:v", "libx264", "-c:a", "aac", "-shortest", str(src)], check=True)
    handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(tmp_path))
    with http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        monkeypatch.setenv("MSD_ALLOW_PRIVATE", "1")
        published = tmp_path / "published"
        published.mkdir()
        try:
            failed = pipeline.process({"sources": [f"http://127.0.0.1:{server.server_port}/speech.mkv"],
                                       "subtitles": subtitle_mode, "model": "tiny", "height": 144},
                                      tmp_path / "work", pipeline.Events("speech", lambda _: None),
                                      lambda path: shutil.copy(path, published))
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
