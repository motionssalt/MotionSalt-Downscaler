"""Real FFmpeg Q5 tests: multi-audio, ASS + font attachments, chapters, PGS image subs, 10-bit/HDR, MP4 fallback/export, job cancel/failure, and Torrent Test 6."""

from pathlib import Path
import struct
import subprocess
import time

from fastapi.testclient import TestClient
import libtorrent as lt
import pytest

from msd.context import Context
from msd.dlog import ActivityLog
from msd.events import EventBus
from msd.media import inspect_video
from msd.processor import process_video_item
from msd.server import create_app


def _make_minimal_pgs_sup(out_sup: Path) -> Path:
    """Build a valid minimal Blu-ray PGS (.sup) bitmap subtitle stream."""
    def seg(pts: int, typ: int, payload: bytes) -> bytes:
        return b"PG" + struct.pack(">IIBH", pts, 0, typ, len(payload)) + payload

    rle = b"\x00\x44\x01\x00\x00" * 2
    pcs = struct.pack(">HHBHBBBHHBBHH", 1920, 1080, 0x10, 0, 0x80, 0, 0, 1, 0, 0, 0, 10, 10)
    wds = struct.pack(">BBHHHH", 1, 0, 10, 10, 4, 2)
    pds = struct.pack(">BBBBBBB", 0, 0, 1, 235, 128, 128, 255)
    ods_data = struct.pack(">HH", 4, 2) + rle
    ods = struct.pack(">HBB", 0, 0, 0xC0) + struct.pack(">I", len(ods_data))[1:] + ods_data
    sup = (
        seg(9000, 0x16, pcs)
        + seg(9000, 0x17, wds)
        + seg(9000, 0x14, pds)
        + seg(9000, 0x15, ods)
        + seg(9000, 0x80, b"")
    )
    out_sup.write_bytes(sup)
    return out_sup


def _make_rich_mkv(
    path: Path,
    *,
    width: int = 1920,
    height: int = 1080,
    duration: str = "1.5",
    pix_fmt: str = "yuv420p",
    hdr: bool = False,
    with_dts: bool = False,
    with_image_sub: bool = False,
):
    tmp_dir = path.parent / f"_build_{path.stem}"
    tmp_dir.mkdir(parents=True, exist_ok=True)
    ass_path = tmp_dir / "track.ass"
    ass_path.write_text(
        "[Script Info]\nTitle: Signs\nPlayResX: 1280\nPlayResY: 720\n"
        "[V4+ Styles]\nFormat: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
        "Style: Default,Arial,36,&H00FFFFFF,&H000000FF,&H00000000,&H64000000,0,0,0,0,100,100,0,0,1,2,0,2,20,20,20,1\n"
        "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
        "Dialogue: 0,0:00:00.10,0:00:01.20,Default,,0,0,0,,Styled ASS line\n",
        encoding="utf-8",
    )
    font_path = tmp_dir / "CustomFont.ttf"
    font_path.write_bytes(b"TTF_DUMMY_FONT_BYTES_" * 32)
    meta_path = tmp_dir / "chapters.ffmeta"
    meta_path.write_text(
        ";FFMETADATA1\n[CHAPTER]\nTIMEBASE=1/1000\nSTART=0\nEND=750\ntitle=Intro\n"
        "[CHAPTER]\nTIMEBASE=1/1000\nSTART=750\nEND=1500\ntitle=Part 2\n",
        encoding="utf-8",
    )
    cmd = [
        "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
        "-f", "lavfi", "-i", f"testsrc2=size={width}x{height}:rate=24:duration={duration}",
        "-f", "lavfi", "-i", f"sine=frequency=440:duration={duration}",
        "-f", "lavfi", "-i", f"sine=frequency=660:duration={duration}",
        "-i", str(ass_path),
        "-i", str(meta_path),
    ]
    maps = ["-map", "0:v:0", "-map", "1:a:0", "-map", "2:a:0", "-map", "3:s:0"]
    if with_image_sub:
        sup_path = _make_minimal_pgs_sup(tmp_dir / "pgs.sup")
        cmd.extend(["-i", str(sup_path)])
        maps.extend(["-map", "5:s:0"])

    cmd.extend([
        "-attach", str(font_path),
        "-metadata:s:t:0", "mimetype=application/x-truetype-font",
        "-metadata:s:t:0", "filename=CustomFont.ttf",
        *maps,
        "-map_metadata", "4",
        "-map_chapters", "4",
        "-c:v:0", "libx264", "-preset", "ultrafast", "-pix_fmt", pix_fmt,
    ])
    if hdr:
        cmd.extend([
            "-color_primaries", "bt2020",
            "-color_trc", "smpte2084",
            "-colorspace", "bt2020nc",
        ])
    if with_dts:
        cmd.extend(["-c:a:0", "dca", "-strict", "-2", "-c:a:1", "aac"])
    else:
        cmd.extend(["-c:a", "aac"])

    cmd.extend([
        "-metadata:s:a:0", "language=eng", "-metadata:s:a:0", "title=English",
        "-metadata:s:a:1", "language=jpn", "-metadata:s:a:1", "title=Japanese",
        "-c:s:0", "ass",
        "-metadata:s:s:0", "language=eng", "-metadata:s:s:0", "title=Styled Signs",
        "-disposition:s:0", "default",
    ])
    if with_image_sub:
        cmd.extend([
            "-c:s:1", "copy",
            "-metadata:s:s:1", "language=jpn", "-metadata:s:s:1", "title=Signs Forced",
            "-disposition:s:1", "forced",
        ])
    cmd.append(str(path))
    subprocess.run(cmd, check=True, capture_output=True)
    return path


def test_downscale_preserves_multiaudio_ass_pgs_fonts_chapters_and_external_subs(tmp_path):
    src = tmp_path / "in" / "Movie_1080p.mkv"
    src.parent.mkdir(parents=True)
    _make_rich_mkv(src, width=1920, height=1080, duration="1.5", with_image_sub=True)
    ext_sub = tmp_path / "in" / "Movie_1080p.es.srt"
    ext_sub.write_text("1\n00:00:00,000 --> 00:00:01,000\nHola\n", encoding="utf-8")
    probe = inspect_video(src)
    assert probe["width"] == 1920 and probe["height"] == 1080
    assert probe["audio_count"] == 2
    assert probe["subtitle_count"] == 2
    assert probe["subtitle_tracks"][0]["codec"] == "ass"
    assert probe["subtitle_tracks"][1]["codec"] == "hdmv_pgs_subtitle"
    assert probe["subtitle_tracks"][1]["is_image_sub"] is True
    assert probe["subtitle_tracks"][1]["forced"] is True
    assert probe["attachments_count"] == 1
    assert probe["chapters_count"] == 2

    item = {
        "id": "it1",
        "filename": src.name,
        "rel_path": src.name,
        "abs_path": str(src),
        "probe": probe,
        "external_subtitles": [{"path": ext_sub.name, "abs_path": str(ext_sub)}],
    }
    res = process_video_item(
        item,
        {"downscale_enabled": True, "target_height": "720p", "preset": "ultrafast", "crf": 23, "output_format": "mkv"},
        out_root=tmp_path / "out",
        work_dir=tmp_path / "work",
    )
    assert res["downscaled"] is True
    v = res["verification"]
    assert v["verified"] is True
    assert v["output_resolution"] == "1280x720"
    assert v["audio_preserved"] is True
    assert v["subtitles_preserved"] is True
    assert v["chapters_preserved"] is True
    assert v["attachments_preserved"] is True
    op = v["output_probe"]
    assert op["pix_fmt"] == "yuv420p"
    assert op["subtitle_count"] == 2
    assert op["subtitle_tracks"][0]["codec"] == "ass"
    assert op["subtitle_tracks"][0]["language"] == "eng"
    assert op["subtitle_tracks"][0]["title"] == "Styled Signs"
    assert op["subtitle_tracks"][0]["default"] is True
    assert op["subtitle_tracks"][1]["codec"] == "hdmv_pgs_subtitle"
    assert op["subtitle_tracks"][1]["language"] == "jpn"
    assert op["subtitle_tracks"][1]["title"] == "Signs Forced"
    assert op["subtitle_tracks"][1]["forced"] is True
    assert any(Path(f["path"]).name == "Movie_1080p.es.srt" for f in res["external_files"])


def test_never_upscale_and_skip_when_at_or_below_target(tmp_path):
    src = tmp_path / "Small_480p.mkv"
    _make_rich_mkv(src, width=854, height=480, duration="1.0")
    item = {"id": "s1", "filename": src.name, "rel_path": src.name, "abs_path": str(src), "probe": inspect_video(src), "external_subtitles": []}
    res = process_video_item(
        item,
        {"downscale_enabled": True, "target_height": "720p", "output_format": "mkv"},
        out_root=tmp_path / "out",
        work_dir=tmp_path / "work",
    )
    assert res["downscaled"] is False
    assert res["verification"]["output_resolution"] == "854x480"
    assert res["verification"]["audio_preserved"] is True


def test_10bit_hdr_downscale_outputs_8bit_yuv420p_even_dims(tmp_path):
    src = tmp_path / "HDR10.mkv"
    _make_rich_mkv(src, width=1280, height=720, duration="1.2", pix_fmt="yuv420p10le", hdr=True)
    probe = inspect_video(src)
    assert probe["bit_depth"] == 10
    assert probe["is_hdr"] is True
    item = {"id": "hdr1", "filename": src.name, "rel_path": src.name, "abs_path": str(src), "probe": probe, "external_subtitles": []}
    res = process_video_item(
        item,
        {"downscale_enabled": True, "target_height": "480p", "preset": "ultrafast", "output_format": "mkv"},
        out_root=tmp_path / "out",
        work_dir=tmp_path / "work",
    )
    assert res["downscaled"] is True
    op = res["verification"]["output_probe"]
    assert op["width"] % 2 == 0 and op["height"] == 480
    assert op["pix_fmt"] == "yuv420p"
    assert op["bit_depth"] == 8


def test_mp4_exports_subs_pgs_and_fonts_and_falls_back_on_dts_audio(tmp_path):
    # 1. AAC MP4 exports ASS subtitle + PGS .sup subtitle + MKV font attachment externally
    aac_src = tmp_path / "Show_AAC.mkv"
    _make_rich_mkv(aac_src, width=1280, height=720, duration="1.0", with_dts=False, with_image_sub=True)
    aac_item = {"id": "m1", "filename": aac_src.name, "rel_path": aac_src.name, "abs_path": str(aac_src), "probe": inspect_video(aac_src), "external_subtitles": []}
    res_mp4 = process_video_item(
        aac_item,
        {"downscale_enabled": True, "target_height": "480p", "preset": "ultrafast", "output_format": "mp4"},
        out_root=tmp_path / "out_mp4",
        work_dir=tmp_path / "work_mp4",
    )
    assert res_mp4["output_filename"] == "Show_AAC.mp4"
    assert res_mp4["container_fallback_reason"] is None
    ext_names = {Path(f["path"]).name for f in res_mp4["external_files"]}
    assert "CustomFont.ttf" in ext_names
    assert any(name.endswith(".ass") for name in ext_names)
    assert any(name.endswith(".sup") for name in ext_names)
    assert res_mp4["verification"]["subtitles_preserved"] is True
    assert res_mp4["verification"]["attachments_preserved"] is True

    # 2. DTS audio source keeps MKV with clear reason
    dts_src = tmp_path / "Movie_DTS.mkv"
    _make_rich_mkv(dts_src, width=1280, height=720, duration="1.0", with_dts=True)
    dts_probe = inspect_video(dts_src)
    assert dts_probe["audio_tracks"][0]["codec"] == "dts"
    dts_item = {"id": "m2", "filename": dts_src.name, "rel_path": dts_src.name, "abs_path": str(dts_src), "probe": dts_probe, "external_subtitles": []}
    res_fb = process_video_item(
        dts_item,
        {"downscale_enabled": True, "target_height": "480p", "preset": "ultrafast", "output_format": "mp4"},
        out_root=tmp_path / "out_dts",
        work_dir=tmp_path / "work_dts",
    )
    assert res_fb["output_filename"] == "Movie_DTS.mkv"
    assert "dts" in (res_fb["container_fallback_reason"] or "").lower()
    assert res_fb["verification"]["audio_preserved"] is True


def test_mp4_embed_mkv_falls_back_to_external_srt_with_warning(tmp_path):
    bus = EventBus("s_mp4", log_dir=str(tmp_path / "logs"))
    alog = ActivityLog(bus)
    try:
        src = tmp_path / "Clip_720p.mkv"
        # Use speech audio so faster-whisper generates real SRT
        speech = Path(__file__).resolve().parent / "fixtures" / "speech_en.ogg"
        subprocess.run(
            [
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "testsrc=size=1280x720:rate=24:duration=4.5",
                "-i", str(speech),
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-shortest",
                str(src),
            ],
            check=True,
            capture_output=True,
        )
        item = {"id": "e1", "filename": src.name, "rel_path": src.name, "abs_path": str(src), "probe": inspect_video(src), "external_subtitles": []}
        res = process_video_item(
            item,
            {
                "downscale_enabled": False,
                "output_format": "mp4",
                "ai_subtitles": {"mode": "missing_only", "model": "tiny", "language": "auto", "output_mode": "embed_mkv"},
            },
            out_root=tmp_path / "out",
            work_dir=tmp_path / "work",
            alog=alog,
        )
        assert res["output_filename"] == "Clip_720p.mp4"
        assert (tmp_path / "out" / "Clip_720p.srt").is_file()
        assert "unavailable for MP4 output" in alog.export_text()
    finally:
        bus.close()


def test_job_cancel_terminates_active_ffmpeg_cleanly(tmp_path):
    ctx = Context(token="tok_cancel", content_dir=str(tmp_path / "content"), allow_private_urls=True, start_heartbeat=False)
    try:
        src = tmp_path / "Long_1080p.mkv"
        _make_rich_mkv(src, width=1920, height=1080, duration="8.0")
        probe = inspect_video(src)
        batch_id = "b_cancel"
        ctx.sources.batches[batch_id] = {
            "batch_id": batch_id,
            "state": "ready",
            "title": "Cancel Batch",
            "error": None,
            "items": [
                {
                    "id": "c1",
                    "filename": src.name,
                    "rel_path": src.name,
                    "abs_path": str(src),
                    "probe": probe,
                    "external_subtitles": [],
                    "selected": True,
                }
            ],
            "unmatched_subtitles": [],
        }
        client = TestClient(create_app(ctx))
        hdrs = {"Authorization": "Bearer tok_cancel"}
        r = client.post("/api/v1/jobs", headers=hdrs, json={"batch_id": batch_id, "target_height": "480p", "preset": "slow"})
        assert r.status_code == 202
        jid = r.json()["id"]
        time.sleep(0.25)
        rc = client.post(f"/api/v1/jobs/{jid}/cancel", headers=hdrs)
        assert rc.status_code == 200
        for _ in range(40):
            js = client.get(f"/api/v1/jobs/{jid}", headers=hdrs).json()
            if js["state"] == "cancelled":
                break
            time.sleep(0.1)
        assert js["state"] == "cancelled"
        assert not (ctx.jobs.root / jid / "outputs" / "Long_1080p.mkv").exists()
        assert not (ctx.jobs.root / jid / "work").exists()
    finally:
        ctx.close()


def test_torrent_to_q4_inspect_to_q5_downscale_end_to_end_and_failure_resilience(tmp_path):
    """Torrent Test 6 + Q5 batch partial failure handling."""
    seed_root = tmp_path / "seed_data" / "SeriesPack"
    seed_root.mkdir(parents=True)
    _make_rich_mkv(seed_root / "Ep01.mkv", width=1280, height=720, duration="1.2")
    (seed_root / "Ep01.en.srt").write_text("1\n00:00:00,000 --> 00:00:01,000\nHello\n", encoding="utf-8")

    fs = lt.file_storage()
    lt.add_files(fs, str(seed_root))
    ct = lt.create_torrent(fs, piece_size=16384)
    lt.set_piece_hashes(ct, str(seed_root.parent))
    tdata = lt.bencode(ct.generate())
    tfile = tmp_path / "pack.torrent"
    tfile.write_bytes(tdata)
    ti = lt.torrent_info(tdata)

    seeder = lt.session({"listen_interfaces": "127.0.0.1:0", "enable_dht": False, "enable_lsd": False, "allow_multiple_connections_per_ip": True})
    atp = lt.add_torrent_params()
    atp.ti = ti
    atp.save_path = str(seed_root.parent)
    sh = seeder.add_torrent(atp)
    sh.resume()
    for _ in range(50):
        if sh.status().is_seeding:
            break
        time.sleep(0.1)
    assert sh.status().is_seeding

    ctx = Context(token="tok_q5", content_dir=str(tmp_path / "content"), allow_private_urls=True, start_heartbeat=False)
    try:
        client = TestClient(create_app(ctx))
        hdrs = {"Authorization": "Bearer tok_q5"}
        r = client.post("/api/v1/inputs/torrent/upload", headers=hdrs, data={"torrent_ack": "true"}, files={"file": ("pack.torrent", tdata, "application/x-bittorrent")})
        assert r.status_code == 202
        tid = r.json()["id"]

        ctx.torrents.add_peer(tid, "127.0.0.1", seeder.listen_port())
        snap = client.get(f"/api/v1/inputs/torrent/{tid}", headers=hdrs).json()
        ep_indices = [f["index"] for f in snap["files"] if f["kind"] == "video"]
        assert len(ep_indices) == 1

        r_sel = client.post(f"/api/v1/inputs/torrent/{tid}/select", headers=hdrs, json={"file_indices": ep_indices})
        assert r_sel.status_code == 200
        for _ in range(80):
            snap = client.get(f"/api/v1/inputs/torrent/{tid}", headers=hdrs).json()
            if snap["status"] == "completed":
                break
            time.sleep(0.1)
        assert snap["status"] == "completed"

        rb = client.post(f"/api/v1/inputs/torrent/{tid}/import", headers=hdrs)
        assert rb.status_code in (200, 202)
        bid = rb.json()["id"]
        for _ in range(40):
            b = client.get(f"/api/v1/inputs/batches/{bid}", headers=hdrs).json()
            if b["state"] == "ready":
                break
            time.sleep(0.1)
        assert b["state"] == "ready"
        assert b["items"][0]["probe"]["resolution"] == "1280x720"
        assert len(b["items"][0]["external_subtitles"]) == 1

        # Add a second missing-file item to verify one failure logs cleanly and the rest succeed
        ctx.sources.batches[bid]["items"].append({
            "id": "bad_item",
            "filename": "CorruptMissing.mkv",
            "rel_path": "CorruptMissing.mkv",
            "abs_path": str(tmp_path / "does_not_exist.mkv"),
            "probe": {"size_bytes": 100, "resolution": "1280x720", "audio_count": 1, "subtitle_count": 0},
            "external_subtitles": [],
            "selected": True,
        })

        rj = client.post(
            "/api/v1/jobs",
            headers=hdrs,
            json={"batch_id": bid, "downscale_enabled": True, "target_height": "480p", "preset": "ultrafast", "output_format": "mkv"},
        )
        assert rj.status_code == 202
        jid = rj.json()["id"]
        for _ in range(80):
            js = client.get(f"/api/v1/jobs/{jid}", headers=hdrs).json()
            if js["state"] in ("completed", "failed"):
                break
            time.sleep(0.15)
        assert js["state"] == "completed"
        assert js["counts"]["done"] == 1
        assert js["counts"]["failed"] == 1
        ok_res = [r for r in js["results"] if r["status"] == "ok"][0]
        assert ok_res["verification"]["output_resolution"] == "854x480"
        assert ok_res["verification"]["audio_preserved"] is True
        assert ok_res["verification"]["subtitles_preserved"] is True
        assert any(f["rel_path"].endswith("Ep01.en.srt") for f in ok_res["external_files"])
    finally:
        ctx.close()
        seeder.pause()
        seeder.remove_torrent(sh)
