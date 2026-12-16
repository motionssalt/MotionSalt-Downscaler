import subprocess
import pytest

from msd.errors import ApiError
from msd.media import drive_link, inspect_video, looks_like_html, validate_url
from msd.subtitles_ai import (
    detect_whisper_device,
    format_srt_ts,
    language_display_and_iso3,
    validate_srt,
)


def test_validate_url_and_drive_link():
    u = validate_url("https://example.com/video.mp4")
    assert u.hostname == "example.com"
    with pytest.raises(ApiError):
        validate_url("file:///etc/passwd")
    with pytest.raises(ApiError):
        validate_url("https://user:pass@example.com/v.mp4")

    resolved, is_drive = drive_link("https://drive.google.com/file/d/1AbC_dEf-123/view?usp=sharing")
    assert is_drive is True
    assert "id=1AbC_dEf-123" in resolved and "confirm=t" in resolved

    resolved_rk, is_drive_rk = drive_link("https://drive.google.com/open?id=XYZ99&resourcekey=rk1")
    assert is_drive_rk is True
    assert "resourcekey=rk1" in resolved_rk

    with pytest.raises(ApiError):
        drive_link("https://drive.google.com/drive/folders/12345")

    plain, is_plain_drive = drive_link("https://cdn.example.com/clip.mkv")
    assert is_plain_drive is False and plain == "https://cdn.example.com/clip.mkv"


def test_looks_like_html_and_inspect_video(tmp_path):
    assert looks_like_html("text/html; charset=utf-8", b"hello") is True
    assert looks_like_html("application/octet-stream", b"<!doctype html><html>") is True
    assert looks_like_html("video/mp4", b"\x00\x00\x00\x18ftypmp42") is False

    clip = tmp_path / "sample.mp4"
    subprocess.run([
        "ffmpeg", "-nostdin", "-y", "-v", "error",
        "-f", "lavfi", "-i", "testsrc2=size=320x240:rate=10:duration=1",
        "-f", "lavfi", "-i", "sine=frequency=440:duration=1",
        "-c:v", "libx264", "-c:a", "aac", str(clip),
    ], check=True)
    info = inspect_video(clip)
    assert info["width"] == 320 and info["height"] == 240
    assert info["audio_count"] == 1


def test_srt_helpers_and_device_detection():
    assert format_srt_ts(3661.25) == "01:01:01,250"
    assert validate_srt("1\n00:00:00,000 --> 00:00:01,500\nHello\n") == {"valid": True, "cues": 1}
    with pytest.raises(ApiError):
        validate_srt("1\n00:00:02,000 --> 00:00:01,000\nBackwards\n")
    assert language_display_and_iso3("en") == ("English", "eng")
    assert language_display_and_iso3("ja") == ("Japanese", "jpn")
    dev, comp, _ = detect_whisper_device()
    assert dev in ("cpu", "cuda") and comp in ("int8", "float16")
