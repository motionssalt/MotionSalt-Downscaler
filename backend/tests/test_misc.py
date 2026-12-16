import time


def test_selftest_ffmpeg_and_activity_endpoints(client):
    r = client.post("/api/v1/selftest")
    assert r.status_code == 202
    deadline = time.monotonic() + 25
    st = r.json()
    while st["state"] == "running" and time.monotonic() < deadline:
        time.sleep(0.05)
        st = client.get("/api/v1/selftest").json()
    assert st["state"] == "done", st
    assert st["result"]["ok"] is True
    assert st["result"]["checks"]["audio_streams"] == 2
    assert st["result"]["checks"]["subtitle_streams"] == 1

    act = client.get("/api/v1/activity").json()
    assert "entries" in act and "rev" in act
    exp = client.get("/api/v1/activity/export")
    assert exp.status_code == 200
    clr = client.post("/api/v1/activity/clear")
    assert clr.status_code == 200


def test_storage_and_shutdown(client, ctx):
    called = []
    ctx.shutdown_cb = lambda: called.append(True)
    st = client.get("/api/v1/storage")
    assert st.status_code == 200
    assert "disk_free_gb" in st.json()

    sd = client.post("/api/v1/shutdown", json={"release_runtime": False})
    assert sd.status_code == 202
    assert sd.json()["state"] == "stopping"
    time.sleep(0.8)
    assert called == [True]
