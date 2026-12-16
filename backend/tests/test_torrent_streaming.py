"""Audit item 10 for torrent sources: finished videos flow into the processing job while the swarm keeps going.

Uses a real libtorrent seeder/leecher pair on loopback (no mocks) and the real FFmpeg processor."""
import time

from fastapi.testclient import TestClient

from msd.context import Context
from msd.domain import attach
from msd.server import create_app
from test_torrent_real import _create_multi_file_torrent, _start_local_seeder


def test_torrent_videos_are_processed_automatically(tmp_path):
    seed_root = tmp_path / "seed"
    bundle = _create_multi_file_torrent(seed_root)
    seeder, _h, seed_port = _start_local_seeder(seed_root, bundle["ti"])
    ctx = Context(token="tok-tor-auto", content_dir=str(tmp_path / "leech"), session_id="tor-auto")
    ctx.allow_private_urls = True
    attach(ctx)
    client = TestClient(create_app(ctx))
    hdrs = {"Authorization": "Bearer tok-tor-auto"}
    try:
        up = client.post("/api/v1/inputs/torrent/upload", headers=hdrs,
                         files={"file": ("s.torrent", bundle["torrent_bytes"], "application/x-bittorrent")},
                         data={"torrent_ack": "true"})
        assert up.status_code == 202, up.text
        tid = up.json()["id"]
        vids = [f["index"] for f in up.json()["files"] if f["filename"] in ("Episode_01.mkv", "Episode_02.mkv")]
        cfg = {"downscale_enabled": True, "target_height": "360p", "preset": "ultrafast", "crf": 28, "output_format": "mkv"}
        sel = client.post(f"/api/v1/inputs/torrent/{tid}/select", headers=hdrs, json={"file_indices": vids, "auto_process": cfg})
        assert sel.status_code == 200, sel.text
        jid = sel.json()["auto_job_id"]
        ctx.torrents.add_peer(tid, "127.0.0.1", seed_port)

        deadline = time.time() + 120
        job = None
        while time.time() < deadline:
            job = client.get(f"/api/v1/jobs/{jid}", headers=hdrs).json()
            if job["state"] in ("completed", "failed", "cancelled"):
                break
            time.sleep(0.5)
        assert job and job["state"] == "completed", job
        ok = [r for r in job["results"] if r["status"] == "ok"]
        assert len(ok) == 2, job["results"]
        assert job["counts"]["failed"] == 0
        assert {r["source_filename"] for r in ok} == {"Episode_01.mkv", "Episode_02.mkv"}
        # the unwanted episode was never queued for processing
        assert all("Unwanted" not in r["source_filename"] for r in job["results"])
    finally:
        ctx.torrents.close()
        ctx.jobs.close()
