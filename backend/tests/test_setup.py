import time


def test_setup_status_and_local_checks(client, ctx):
    r = client.get("/api/v1/setup/status")
    assert r.status_code == 200
    assert r.json()["state"] == "idle"

    r2 = client.post("/api/v1/setup/start", json={"install_optional": False})
    assert r2.status_code == 202

    deadline = time.monotonic() + 20
    st = r2.json()
    while st["state"] == "running" and time.monotonic() < deadline:
        time.sleep(0.05)
        st = client.get("/api/v1/setup/status").json()

    assert st["state"] == "done", st
    assert st["percent"] == 100.0
    caps = st["capabilities"]
    assert caps["ffmpeg_version"]
    assert caps["ffprobe_version"]


def test_setup_retry_invalid_step_returns_422(client):
    r = client.post("/api/v1/setup/retry", json={"step": "nonexistent"})
    assert r.status_code == 422
