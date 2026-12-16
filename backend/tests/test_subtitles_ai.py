"""Real Faster-Whisper AI Subtitle Generation tests (EN, JA, multi-audio, missing_only vs all, External SRT vs Embed MKV)."""
from pathlib import Path
import subprocess

from msd.dlog import ActivityLog
from msd.events import EventBus
from msd.media import inspect_video
from msd.processor import process_video_item
from msd.subtitles_ai import validate_srt

FIXTURES = Path(__file__).resolve().parent / "fixtures"


def _make_speech_video(
    out_path: Path,
    audio_path: Path,
    *,
    second_audio: Path | None = None,
    embedded_ass: bool = False,
    width: int = 640,
    height: int = 360,
):
    out_path.parent.mkdir(parents=True, exist_ok=True)
    cmd = [
        "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
        "-f", "lavfi", "-i", f"testsrc=size={width}x{height}:rate=24:duration=4.5",
        "-i", str(audio_path),
    ]
    maps = ["-map", "0:v:0", "-map", "1:a:0"]
    extra_in = 2
    if second_audio is not None:
        cmd.extend(["-i", str(second_audio)])
        maps.extend(["-map", f"{extra_in}:a:0"])
        extra_in += 1

    ass_file = None
    if embedded_ass:
        ass_file = out_path.with_suffix(".tmp.ass")
        ass_file.write_text(
            "[Script Info]\nTitle: Existing\n[V4+ Styles]\n"
            "Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n"
            "Style: Default,Arial,24,&H00FFFFFF,&H000000FF,&H00000000,&H64000000,0,0,0,0,100,100,0,0,1,1,0,2,10,10,10,1\n"
            "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"
            "Dialogue: 0,0:00:00.00,0:00:02.00,Default,,0,0,0,,Original embedded track\n",
            encoding="utf-8",
        )
        cmd.extend(["-i", str(ass_file)])
        maps.extend(["-map", f"{extra_in}:s:0"])

    cmd.extend(maps)
    cmd.extend(["-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest"])
    if embedded_ass:
        cmd.extend(["-c:s", "ass", "-metadata:s:s:0", "language=eng", "-disposition:s:0", "default"])
    cmd.append(str(out_path))
    subprocess.run(cmd, check=True, capture_output=True)
    if ass_file:
        ass_file.unlink(missing_ok=True)


def test_ai_subtitles_off_by_default(tmp_path):
    vid = tmp_path / "no_sub.mkv"
    _make_speech_video(vid, FIXTURES / "speech_en.ogg")
    item = {"id": "i0", "filename": vid.name, "rel_path": vid.name, "abs_path": str(vid), "probe": inspect_video(vid), "external_subtitles": []}
    res = process_video_item(
        item,
        {"downscale_enabled": False, "output_format": "mkv", "ai_subtitles": {"mode": "off"}},
        out_root=tmp_path / "out",
        work_dir=tmp_path / "work",
    )
    assert res["ai_subtitle"]["skipped"] is True
    assert not (tmp_path / "out" / "no_sub.srt").exists()


def test_ai_subtitles_english_and_japanese_external_srt_autodetect(tmp_path):
    bus = EventBus("s1", log_dir=str(tmp_path / "logs"))
    alog = ActivityLog(bus)
    try:
        # 1. English speech, auto-detect, External SRT (default)
        en_vid = tmp_path / "src" / "Lesson_EN.mkv"
        _make_speech_video(en_vid, FIXTURES / "speech_en.ogg")
        en_item = {"id": "en1", "filename": en_vid.name, "rel_path": en_vid.name, "abs_path": str(en_vid), "probe": inspect_video(en_vid), "external_subtitles": []}
        res_en = process_video_item(
            en_item,
            {
                "downscale_enabled": False,
                "output_format": "mkv",
                "ai_subtitles": {"mode": "missing_only", "model": "tiny", "language": "auto", "output_mode": "external_srt"},
            },
            out_root=tmp_path / "out_en",
            work_dir=tmp_path / "work_en",
            alog=alog,
        )
        assert res_en["ai_subtitle"]["language"] == "en"
        assert res_en["ai_subtitle"]["cues"] >= 1
        srt_en = tmp_path / "out_en" / "Lesson_EN.srt"
        assert srt_en.is_file()
        srt_en_text = srt_en.read_text(encoding="utf-8")
        assert validate_srt(srt_en_text)["valid"]
        assert "hello" in srt_en_text.lower() or "welcome" in srt_en_text.lower() or "testing" in srt_en_text.lower()

        # 2. Japanese speech, auto-detect, External SRT
        ja_vid = tmp_path / "src" / "Episode_JA.mkv"
        _make_speech_video(ja_vid, FIXTURES / "speech_ja.ogg")
        ja_item = {"id": "ja1", "filename": ja_vid.name, "rel_path": ja_vid.name, "abs_path": str(ja_vid), "probe": inspect_video(ja_vid), "external_subtitles": []}
        res_ja = process_video_item(
            ja_item,
            {
                "downscale_enabled": False,
                "output_format": "mkv",
                "ai_subtitles": {"mode": "missing_only", "model": "tiny", "language": "auto", "output_mode": "external_srt"},
            },
            out_root=tmp_path / "out_ja",
            work_dir=tmp_path / "work_ja",
            alog=alog,
        )
        assert res_ja["ai_subtitle"]["language"] == "ja"
        assert res_ja["ai_subtitle"]["cues"] >= 1
        srt_ja = tmp_path / "out_ja" / "Episode_JA.srt"
        assert srt_ja.is_file()
        assert validate_srt(srt_ja.read_text(encoding="utf-8"))["valid"]

        log_dump = alog.export_text()
        assert "Starting subtitle generation" in log_dump
        assert "Language detected:" in log_dump
        assert "Subtitle transcription completed" in log_dump
    finally:
        bus.close()


def test_ai_subtitles_missing_only_skips_and_embed_mkv_preserves_multiaudio_and_existing_subs(tmp_path):
    vid = tmp_path / "src" / "DualAudio_WithSub.mkv"
    _make_speech_video(vid, FIXTURES / "speech_en.ogg", second_audio=FIXTURES / "speech_ja.ogg", embedded_ass=True)
    probe = inspect_video(vid)
    assert probe["audio_count"] == 2
    assert probe["subtitle_count"] == 1
    assert probe["subtitle_tracks"][0]["default"] is True

    item = {"id": "da1", "filename": vid.name, "rel_path": vid.name, "abs_path": str(vid), "probe": probe, "external_subtitles": []}

    # 1. missing_only MUST skip when existing embedded subtitles exist
    res_skip = process_video_item(
        item,
        {
            "downscale_enabled": False,
            "output_format": "mkv",
            "ai_subtitles": {"mode": "missing_only", "model": "tiny", "language": "auto", "output_mode": "embed_mkv"},
        },
        out_root=tmp_path / "out_skip",
        work_dir=tmp_path / "work_skip",
    )
    assert res_skip["ai_subtitle"]["skipped"] is True

    # 2. all + embed_mkv embeds as track #1 without video re-encoding and keeps original default flag untouched
    res_embed = process_video_item(
        item,
        {
            "downscale_enabled": False,
            "output_format": "mkv",
            "ai_subtitles": {"mode": "all", "model": "tiny", "language": "en", "output_mode": "embed_mkv"},
        },
        out_root=tmp_path / "out_embed",
        work_dir=tmp_path / "work_embed",
    )
    assert res_embed["downscaled"] is False
    op = res_embed["verification"]["output_probe"]
    assert op["audio_count"] == 2
    assert op["subtitle_count"] == 2
    assert op["subtitle_tracks"][0]["codec"] == "ass"
    assert op["subtitle_tracks"][0]["default"] is True
    assert op["subtitle_tracks"][1]["codec"] == "subrip"
    assert op["subtitle_tracks"][1]["language"] == "eng"
    assert "AI Generated" in (op["subtitle_tracks"][1]["title"] or "")
    assert op["subtitle_tracks"][1]["default"] is False


def test_ai_subtitles_all_never_overwrites_existing_srt(tmp_path):
    vid = tmp_path / "src" / "Episode_Existing.mkv"
    _make_speech_video(vid, FIXTURES / "speech_en.ogg")
    ext_orig = tmp_path / "src" / "Episode_Existing.srt"
    orig_text = "1\n00:00:00,000 --> 00:00:01,500\nOriginal human subtitle\n"
    ext_orig.write_text(orig_text, encoding="utf-8")
    out_dir = tmp_path / "out"
    out_dir.mkdir(parents=True)

    item = {
        "id": "ex1",
        "filename": vid.name,
        "rel_path": vid.name,
        "abs_path": str(vid),
        "probe": inspect_video(vid),
        "external_subtitles": [{"path": ext_orig.name, "abs_path": str(ext_orig)}],
    }
    res = process_video_item(
        item,
        {
            "downscale_enabled": False,
            "output_format": "mkv",
            "ai_subtitles": {"mode": "all", "model": "tiny", "language": "en", "output_mode": "external_srt"},
        },
        out_root=out_dir,
        work_dir=tmp_path / "work",
    )
    copied_orig = out_dir / "Episode_Existing.srt"
    assert copied_orig.read_text(encoding="utf-8") == orig_text
    ai_srt = Path(res["ai_subtitle"]["srt_path"])
    assert ai_srt.is_file()
    assert ai_srt.name == "Episode_Existing.en.ai.srt"
    assert validate_srt(ai_srt.read_text(encoding="utf-8"))["valid"]


def test_subtitles_cpu_fallback_warning(monkeypatch):
    import ctranslate2
    from msd import subtitles_ai
    monkeypatch.setattr(ctranslate2, "get_cuda_device_count", lambda: 0)
    device, compute, warn = subtitles_ai.detect_whisper_device()
    assert device == "cpu"
    assert compute == "int8"
    assert warn is not None and "CPU" in warn
