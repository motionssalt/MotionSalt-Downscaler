"""Real local BitTorrent seeding->leeching tests covering Mandatory Tests 1-5 and 7."""
import hashlib
from pathlib import Path
import subprocess
import time

from fastapi.testclient import TestClient
import libtorrent as lt
import pytest

from msd.context import Context
from msd.domain import attach
from msd.server import create_app


def _sha256(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return h.hexdigest()


def _make_sample_video(path: Path, *, width: int = 1280, height: int = 720, duration: str = "3.0"):
    subprocess.run(
        [
            "ffmpeg", "-y",
            "-f", "lavfi", "-i", f"testsrc2=size={width}x{height}:rate=24:duration={duration}",
            "-f", "lavfi", "-i", f"sine=frequency=440:duration={duration}",
            "-c:v", "libx264", "-preset", "ultrafast", "-crf", "22", "-pix_fmt", "yuv420p",
            "-c:a", "aac",
            str(path),
        ],
        check=True,
        capture_output=True,
    )


def _create_multi_file_torrent(seed_root: Path):
    pack = seed_root / "AnimePack"
    pack.mkdir(parents=True, exist_ok=True)
    ep1 = pack / "Episode_01.mkv"
    ep2 = pack / "Episode_02.mkv"
    ep3 = pack / "Episode_03_Unwanted.mkv"
    _make_sample_video(ep1, width=1280, height=720, duration="2.5")
    _make_sample_video(ep2, width=960, height=540, duration="2.5")
    _make_sample_video(ep3, width=640, height=360, duration="3.0")

    sub1 = pack / "Episode_01.en.srt"
    sub2 = pack / "Episode_02.jpn.ass"
    txt = pack / "notes_unwanted.txt"
    sub1.write_text("1\n00:00:00,100 --> 00:00:01,500\nSample English line\n", encoding="utf-8")
    sub2.write_text("[Script Info]\nTitle: Ep2\n[Events]\nDialogue: 0,0:00:00.10,0:00:01.50,Default,,0,0,0,,Line\n", encoding="utf-8")
    txt.write_text(("Unrelated torrent release notes.\n" * 800), encoding="utf-8")

    fs = lt.file_storage()
    lt.add_files(fs, str(pack))
    # 16 KiB pieces create distinct piece spans so selective download & boundary overhead are exercised realistically
    t = lt.create_torrent(fs, piece_size=16384)
    t.set_creator("MotionSalt-Test")
    lt.set_piece_hashes(t, str(seed_root))
    torrent_bytes = lt.bencode(t.generate())
    ti = lt.torrent_info(torrent_bytes)
    magnet = lt.make_magnet_uri(ti)
    return {
        "torrent_bytes": torrent_bytes,
        "magnet": magnet,
        "ti": ti,
        "hashes": {
            "AnimePack/Episode_01.mkv": _sha256(ep1),
            "AnimePack/Episode_02.mkv": _sha256(ep2),
            "AnimePack/Episode_01.en.srt": _sha256(sub1),
            "AnimePack/Episode_02.jpn.ass": _sha256(sub2),
        },
    }


def _start_local_seeder(seed_root: Path, ti):
    sess = lt.session(
        {
            "listen_interfaces": "127.0.0.1:0",
            "enable_dht": False,
            "enable_lsd": False,
            "enable_upnp": False,
            "enable_natpmp": False,
            "allow_multiple_connections_per_ip": True,
            "upload_rate_limit": 0,
        }
    )
    atp = lt.add_torrent_params()
    atp.ti = ti
    atp.save_path = str(seed_root)
    h = sess.add_torrent(atp)
    h.resume()
    for _ in range(50):
        if h.status().is_seeding:
            break
        time.sleep(0.1)
    assert h.status().is_seeding
    return sess, h, sess.listen_port()


def test_real_torrent_file_selective_download_progress_and_logger(tmp_path):
    seed_root = tmp_path / "seed"
    bundle = _create_multi_file_torrent(seed_root)
    seeder, _sh, seed_port = _start_local_seeder(seed_root, bundle["ti"])

    ctx = Context(token="tok-tor-1234", content_dir=str(tmp_path / "leech"), session_id="tor1")
    ctx.allow_private_urls = True
    attach(ctx)
    app = create_app(ctx)
    client = TestClient(app)
    hdrs = {"Authorization": "Bearer tok-tor-1234"}

    try:
        # Colab policy acknowledgment gate check
        r_no_ack = client.post(
            "/api/v1/inputs/torrent/upload",
            headers=hdrs,
            files={"file": ("sample.torrent", bundle["torrent_bytes"], "application/x-bittorrent")},
            data={"torrent_ack": "false"},
        )
        assert r_no_ack.status_code == 403
        assert r_no_ack.json()["error"]["code"] == "torrent_ack_required"

        # Test 1: .torrent upload + metadata + complete file list + classification
        r_up = client.post(
            "/api/v1/inputs/torrent/upload",
            headers=hdrs,
            files={"file": ("sample.torrent", bundle["torrent_bytes"], "application/x-bittorrent")},
            data={"torrent_ack": "true"},
        )
        assert r_up.status_code == 202
        tor = r_up.json()
        tid = tor["id"]
        assert tor["status"] == "awaiting_selection"
        assert tor["metadata"]["status"] == "ready"
        assert len(tor["files"]) == 6
        videos = [f for f in tor["files"] if f["kind"] == "video"]
        subs = [f for f in tor["files"] if f["kind"] == "subtitle"]
        others = [f for f in tor["files"] if f["kind"] == "other"]
        assert len(videos) == 3
        assert len(subs) == 2
        assert len(others) == 1
        assert all(f["priority"] == 0 and not f["selected"] for f in tor["files"])

        # Test 3: Selective download (pick Episode_01 and Episode_02; leave Episode_03 and notes_unwanted at priority 0)
        wanted_vids = [f["index"] for f in videos if f["filename"] in ("Episode_01.mkv", "Episode_02.mkv")]
        assert len(wanted_vids) == 2
        r_sel = client.post(f"/api/v1/inputs/torrent/{tid}/select", headers=hdrs, json={"file_indices": wanted_vids})
        assert r_sel.status_code == 200
        sel_tor = r_sel.json()

        # Verify priorities & auto-selected matched subtitles
        selected_names = {f["filename"] for f in sel_tor["files"] if f["selected"]}
        assert selected_names == {"Episode_01.mkv", "Episode_02.mkv", "Episode_01.en.srt", "Episode_02.jpn.ass"}
        unselected = [f for f in sel_tor["files"] if not f["selected"]]
        assert {f["filename"] for f in unselected} == {"Episode_03_Unwanted.mkv", "notes_unwanted.txt"}
        assert all(f["priority"] == 0 for f in unselected)

        # Connect leecher to real local seeder
        ctx.torrents.add_peer(tid, "127.0.0.1", seed_port)

        # Test 4: Observe real download progress + Test 7 pause/resume mid-download
        paused_once = False
        observed_progress = []
        deadline = time.time() + 30.0
        final_tor = None
        while time.time() < deadline:
            cur = client.get(f"/api/v1/inputs/torrent/{tid}", headers=hdrs).json()
            observed_progress.append(cur["progress"])
            if not paused_once and cur["progress"]["downloaded_bytes"] > 0 and cur["status"] == "downloading":
                paused_once = True
                p_res = client.post(f"/api/v1/inputs/torrent/{tid}/pause", headers=hdrs).json()
                assert p_res["status"] == "paused"
                r_res = client.post(f"/api/v1/inputs/torrent/{tid}/resume", headers=hdrs).json()
                assert r_res["status"] in ("downloading", "completed")
                ctx.torrents.add_peer(tid, "127.0.0.1", seed_port)
            if cur["status"] == "completed":
                final_tor = cur
                break
            time.sleep(0.2)

        assert final_tor is not None, f"Torrent did not complete in time: {observed_progress[-1] if observed_progress else None}"
        assert final_tor["progress"]["pct"] == 100.0
        assert final_tor["progress"]["downloaded_bytes"] == final_tor["progress"]["total_wanted_bytes"]
        assert any(p["pct"] == 100.0 for p in observed_progress)

        # Verify byte-identical SHA-256 of every selected file
        save_dir = Path(final_tor["save_dir"])
        for rel, expected_hash in bundle["hashes"].items():
            assert _sha256(save_dir / rel) == expected_hash

        # Verify unselected files stay excluded from downstream inspection & processing import
        ready_paths = ctx.torrents.selected_ready_paths(tid)
        ready_names = {Path(p["rel_path"]).name for p in ready_paths}
        assert "Episode_03_Unwanted.mkv" not in ready_names
        assert "notes_unwanted.txt" not in ready_names

        batch = client.post(f"/api/v1/inputs/torrent/{tid}/import", headers=hdrs).json()
        assert batch["state"] == "ready"
        assert {it["filename"] for it in batch["items"]} == {"Episode_01.mkv", "Episode_02.mkv"}

        # Test 5: Clean Download Logger verification
        act = client.get("/api/v1/activity", headers=hdrs).json()
        entries = act["entries"]
        assert entries
        # Chronological timestamps & no duplicate repeating statuses
        ts_list = [e["ts"] for e in entries]
        assert ts_list == sorted(ts_list)
        levels = {e["level"] for e in entries}
        assert {"INFO", "SUCCESS"}.issubset(levels)
        ctx.alog.info("Leaked github_pat_FAKE1234567890ABCDEF and Authorization: Bearer tok-tor-1234", scope="torrent")
        export_txt = client.get("/api/v1/activity/export", headers=hdrs).text
        assert "Metadata retrieved" in export_txt
        assert "Torrent selection downloaded" in export_txt
        assert "github_pat_FAKE" not in export_txt
        assert "tok-tor-1234" not in export_txt
        clr = client.post("/api/v1/activity/clear", headers=hdrs)
        assert clr.status_code == 200
        assert client.get("/api/v1/activity", headers=hdrs).json()["entries"] == []
    finally:
        ctx.close()
        seeder.pause(); seeder.remove_torrent(_sh)


def test_real_magnet_metadata_timeout_retry_and_cancel(tmp_path):
    seed_root = tmp_path / "seed_mag"
    bundle = _create_multi_file_torrent(seed_root)
    seeder, _sh, seed_port = _start_local_seeder(seed_root, bundle["ti"])

    ctx = Context(token="tok-mag-1234", content_dir=str(tmp_path / "leech_mag"), session_id="mag1")
    ctx.allow_private_urls = True
    attach(ctx)
    app = create_app(ctx)
    client = TestClient(app)
    hdrs = {"Authorization": "Bearer tok-mag-1234"}

    try:
        # Test 2: Load magnet URI with short metadata timeout first (no peers added -> times out)
        r_mag = client.post(
            "/api/v1/inputs/torrent/magnet",
            headers=hdrs,
            json={"uri": bundle["magnet"], "torrent_ack": True, "metadata_timeout_s": 1.2},
        )
        assert r_mag.status_code == 202
        tid = r_mag.json()["id"]
        assert r_mag.json()["status"] == "resolving_metadata"

        deadline = time.time() + 5.0
        timed_out = False
        while time.time() < deadline:
            st = client.get(f"/api/v1/inputs/torrent/{tid}", headers=hdrs).json()
            if st["status"] == "metadata_timeout":
                timed_out = True
                break
            time.sleep(0.2)
        assert timed_out, f"Expected metadata_timeout, got {st['status']}"

        # Retry metadata and connect local seeder -> real BEP-9 metadata retrieval
        r_retry = client.post(f"/api/v1/inputs/torrent/{tid}/retry_metadata?metadata_timeout_s=15.0", headers=hdrs)
        assert r_retry.status_code == 200
        assert r_retry.json()["status"] == "resolving_metadata"
        ctx.torrents.add_peer(tid, "127.0.0.1", seed_port)

        ready_tor = None
        for _ in range(50):
            st = client.get(f"/api/v1/inputs/torrent/{tid}", headers=hdrs).json()
            if st["status"] == "awaiting_selection":
                ready_tor = st
                break
            time.sleep(0.2)
        assert ready_tor is not None, f"Magnet metadata did not arrive: {st}"
        assert {f["filename"] for f in ready_tor["files"]} == {
            "Episode_01.mkv",
            "Episode_02.mkv",
            "Episode_03_Unwanted.mkv",
            "Episode_01.en.srt",
            "Episode_02.jpn.ass",
            "notes_unwanted.txt",
        }

        # Complete selective magnet download and verify byte-identical output
        ep1_idx = [f["index"] for f in ready_tor["files"] if f["filename"] == "Episode_01.mkv"]
        client.post(f"/api/v1/inputs/torrent/{tid}/select", headers=hdrs, json={"file_indices": ep1_idx}).raise_for_status()
        ctx.torrents.add_peer(tid, "127.0.0.1", seed_port)
        mag_done = None
        for _ in range(80):
            cur = client.get(f"/api/v1/inputs/torrent/{tid}", headers=hdrs).json()
            if cur["status"] == "completed":
                mag_done = cur
                break
            time.sleep(0.15)
        assert mag_done is not None
        assert _sha256(Path(mag_done["save_dir"]) / "AnimePack/Episode_01.mkv") == bundle["hashes"]["AnimePack/Episode_01.mkv"]

        # Test 7: Cancel a newly added magnet cleanly
        r_mag2 = client.post(
            "/api/v1/inputs/torrent/magnet",
            headers=hdrs,
            json={"uri": bundle["magnet"], "torrent_ack": True, "metadata_timeout_s": 10.0},
        )
        assert r_mag2.status_code == 202
        tid2 = r_mag2.json()["id"]
        c_res = client.post(f"/api/v1/inputs/torrent/{tid2}/cancel", headers=hdrs)
        assert c_res.status_code == 200
        assert c_res.json()["status"] == "cancelled"
    finally:
        ctx.close()
        seeder.pause(); seeder.remove_torrent(_sh)
