import functools, http.server, shutil, subprocess, sys, threading
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "actions"))
import pipeline

def test_download_encode_upload(tmp_path, monkeypatch):
    src = tmp_path / "in.mp4"
    subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=640x480:rate=24:duration=2",
                    "-c:v", "libx264", "-qp", "0", str(src)], check=True)
    handler = functools.partial(http.server.SimpleHTTPRequestHandler, directory=str(tmp_path))
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    monkeypatch.setenv("MSD_ALLOW_PRIVATE", "1")
    events, uploaded = [], []
    def upload(f):
        shutil.copy(f, tmp_path / "published.mkv"); uploaded.append(f.name)
    url = f"http://127.0.0.1:{server.server_port}/"
    failed = pipeline.process({"sources": [url + "in.mp4", url + "missing.mp4"], "height": 360},
                              tmp_path / "work", pipeline.Events("t", lambda e: events.append(e[-1])), upload)
    server.shutdown()
    done = next(e for e in events if e["stage"] == "done")
    assert failed == ["file2"] and uploaded == ["file1-1.mkv"]
    assert done["final_bytes"] < done["original_bytes"]

def test_never_upscales():
    assert "-vf" not in pipeline.encode_cmd("a", "b", "balanced", 1080, 480)
    assert "lossless=1" in pipeline.encode_cmd("a", "b", "lossless", None, 480)
