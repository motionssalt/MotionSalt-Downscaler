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


def test_setup_step_order_and_diagnostics(client):
    st = client.get("/api/v1/setup/status").json()
    assert [s["id"] for s in st["steps"]] == [
        "python", "gpu_check", "ffmpeg", "dependencies", "verify", "download_engine", "processing_engine"
    ]
    assert st["ready"] is False
    diag = client.get("/api/v1/setup/diagnostics").json()
    for key in ("python", "libtorrent", "cuda", "gpus", "ffmpeg", "nvenc_usable", "dependencies", "setup_state", "ready", "connection"):
        assert key in diag, key
    assert "version" in diag["python"] and "path" in diag["python"]


def test_setup_does_not_short_circuit_when_not_ready(ctx, client):
    from msd.deps import DependencyManager
    ctx.setup.deps = DependencyManager(packages={"libtorrent": {"module": "msd_definitely_missing_xyz", "pip": ["msd_definitely_missing_xyz"]}})
    r = client.post("/api/v1/setup/start", json={"install_optional": False})
    assert r.status_code == 202
    deadline = time.monotonic() + 20
    st = r.json()
    while st["state"] == "running" and time.monotonic() < deadline:
        time.sleep(0.05)
        st = client.get("/api/v1/setup/status").json()
    assert st["state"] == "done"
    assert st["ready"] is False
    assert st["dependencies"]["state"] == "not_run"
    # Calling /setup/start again when ready=False must run setup again, not stay stuck.
    ctx.setup.deps = DependencyManager(packages={"libtorrent": {"module": "json", "pip": []}})
    r2 = client.post("/api/v1/setup/start", json={"install_optional": False})
    assert r2.status_code == 202
    deadline = time.monotonic() + 20
    st2 = r2.json()
    while st2["state"] == "running" and time.monotonic() < deadline:
        time.sleep(0.05)
        st2 = client.get("/api/v1/setup/status").json()
    assert st2["state"] == "done" and st2["ready"] is True
