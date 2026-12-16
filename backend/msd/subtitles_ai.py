"""Optional AI subtitle generation using Faster-Whisper (independent of downscaling)."""
from __future__ import annotations

import os
from pathlib import Path
import re
import subprocess
import time

from .errors import ApiError

VALID_MODELS = ("tiny", "base", "small", "medium", "large-v3")
DEFAULT_MODEL = "medium"

WHISPER_LANGUAGES = {
    "auto": ("Auto-detect", "und"),
    "en": ("English", "eng"),
    "ja": ("Japanese", "jpn"),
    "ko": ("Korean", "kor"),
    "zh": ("Chinese", "chi"),
    "fr": ("French", "fre"),
    "es": ("Spanish", "spa"),
    "de": ("German", "ger"),
    "pt": ("Portuguese", "por"),
    "it": ("Italian", "ita"),
    "ru": ("Russian", "rus"),
    "ar": ("Arabic", "ara"),
    "hi": ("Hindi", "hin"),
    "id": ("Indonesian", "ind"),
    "th": ("Thai", "tha"),
    "vi": ("Vietnamese", "vie"),
    "tr": ("Turkish", "tur"),
    "pl": ("Polish", "pol"),
    "nl": ("Dutch", "dut"),
    "uk": ("Ukrainian", "ukr"),
}

_SRT_TS_RE = re.compile(r"^\d{2}:\d{2}:\d{2},\d{3} --> \d{2}:\d{2}:\d{2},\d{3}$")


def format_srt_ts(seconds: float) -> str:
    ms_total = max(0, int(round(seconds * 1000)))
    h, rem = divmod(ms_total, 3_600_000)
    m, rem = divmod(rem, 60_000)
    s, ms = divmod(rem, 1000)
    return f"{h:02d}:{m:02d}:{s:02d},{ms:03d}"


def validate_srt(text: str) -> dict:
    """Validate SRT structure and timestamp formatting cleanly."""
    blocks = [b.strip() for b in re.split(r"\r?\n\r?\n+", text.strip()) if b.strip()]
    cue_count = 0
    for idx, block in enumerate(blocks, start=1):
        lines = block.splitlines()
        if len(lines) < 3:
            raise ApiError(500, "invalid_srt", f"Malformed SRT block #{idx}")
        if not lines[0].strip().isdigit():
            raise ApiError(500, "invalid_srt", f"SRT block #{idx} missing cue number")
        ts_line = lines[1].strip()
        if not _SRT_TS_RE.match(ts_line):
            raise ApiError(500, "invalid_srt", f"Invalid SRT timestamp: {ts_line}")
        start_s, end_s = ts_line.split(" --> ")
        if end_s < start_s:
            raise ApiError(500, "invalid_srt", f"Negative SRT duration in block #{idx}")
        cue_count += 1
    return {"valid": True, "cues": cue_count}


def detect_whisper_device() -> tuple[str, str, str | None]:
    """Return (device, compute_type, warning_or_none)."""
    try:
        import ctranslate2
        if ctranslate2.get_cuda_device_count() > 0:
            return "cuda", "float16", None
    except Exception:
        pass
    return (
        "cpu",
        "int8",
        "No compatible CUDA GPU available for Faster-Whisper; falling back to CPU (int8), which is slower.",
    )


def has_existing_subtitles(item: dict) -> bool:
    probe = item.get("probe") or {}
    if probe.get("subtitle_count", 0) > 0 or probe.get("subtitle_tracks"):
        return True
    if item.get("external_subtitles"):
        return True
    return False


def should_generate_subtitles(item: dict, mode: str) -> tuple[bool, str]:
    mode = (mode or "off").lower()
    if mode == "off":
        return False, "AI subtitle generation disabled"
    if mode == "all":
        return True, "Enabled for all selected videos"
    if mode == "missing_only":
        if has_existing_subtitles(item):
            return False, "Existing embedded or external subtitles detected"
        return True, "No existing subtitles detected"
    raise ApiError(422, "invalid_params", f"Unsupported AI subtitle mode: {mode}")


def extract_audio_wav(
    video_path: Path,
    wav_path: Path,
    audio_stream_order: int = 0,
    cancel_event=None,
):
    cmd = [
        "ffmpeg",
        "-y",
        "-hide_banner",
        "-loglevel",
        "error",
        "-i",
        str(video_path),
        "-map",
        f"0:a:{max(0, int(audio_stream_order))}",
        "-vn",
        "-ac",
        "1",
        "-ar",
        "16000",
        "-f",
        "wav",
        str(wav_path),
    ]
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    while proc.poll() is None:
        if cancel_event and cancel_event.is_set():
            proc.terminate()
            proc.wait(timeout=5)
            raise ApiError(499, "cancelled", "Subtitle audio extraction cancelled.")
        time.sleep(0.1)
    _, err = proc.communicate()
    if proc.returncode != 0:
        raise ApiError(422, "audio_extract_failed", f"Audio extraction failed: {(err or '').strip() or proc.returncode}")


def safe_srt_target(video_out_path: Path, lang_code: str | None = None) -> Path:
    """Choose a non-destructive external SRT path alongside the video without overwriting existing subtitles."""
    base = video_out_path.with_suffix("")
    primary = base.with_suffix(".srt")
    if not primary.exists():
        return primary
    suffix = f".{lang_code}.ai.srt" if lang_code else ".ai.srt"
    candidate = Path(str(base) + suffix)
    if not candidate.exists():
        return candidate
    for i in range(2, 100):
        numbered = Path(f"{base}.{lang_code or 'sub'}.ai{i}.srt")
        if not numbered.exists():
            return numbered
    return Path(f"{base}.{int(time.time())}.ai.srt")


def language_display_and_iso3(code: str | None) -> tuple[str, str]:
    c = (code or "und").lower()
    if c in WHISPER_LANGUAGES:
        return WHISPER_LANGUAGES[c]
    return (c.upper() if c != "und" else "Unknown"), (c[:3] if len(c) >= 3 else "und")


_MODEL_CACHE: dict[tuple[str, str, str], object] = {}


def _load_model(model_name: str, device: str, compute_type: str, cache_dir: str | None):
    key = (model_name, device, compute_type)
    if key in _MODEL_CACHE:
        return _MODEL_CACHE[key]
    from faster_whisper import WhisperModel
    kwargs = {"device": device, "compute_type": compute_type}
    if cache_dir:
        kwargs["download_root"] = cache_dir
    m = WhisperModel(model_name, **kwargs)
    _MODEL_CACHE[key] = m
    return m


def generate_srt_for_video(
    video_path: Path,
    *,
    srt_out_path: Path,
    work_dir: Path,
    model_name: str = DEFAULT_MODEL,
    language: str = "auto",
    audio_stream_order: int = 0,
    cache_dir: str | None = None,
    cancel_event=None,
    on_progress=None,
    alog=None,
) -> dict:
    model_name = (model_name or DEFAULT_MODEL).lower()
    if model_name not in VALID_MODELS:
        raise ApiError(422, "invalid_params", f"Unsupported Faster-Whisper model: {model_name}")
    lang = (language or "auto").lower()
    lang_arg = None if lang in ("auto", "") else lang

    work_dir.mkdir(parents=True, exist_ok=True)
    wav_path = work_dir / f"{video_path.stem}.16k.wav"
    t0 = time.monotonic()

    if alog:
        alog.info(f"Starting subtitle generation for {video_path.name}.", scope="subtitle")

    try:
        extract_audio_wav(video_path, wav_path, audio_stream_order=audio_stream_order, cancel_event=cancel_event)

        device, compute_type, warn = detect_whisper_device()
        if warn and alog:
            alog.warning(warn, scope="subtitle")

        if lang_arg is None and alog:
            alog.info("Detecting audio language...", scope="subtitle")

        if alog:
            alog.info(f"Loading Faster-Whisper {model_name} ({device}/{compute_type})...", scope="subtitle")

        try:
            model = _load_model(model_name, device, compute_type, cache_dir)
        except Exception as exc:
            if device == "cuda":
                if alog:
                    alog.warning(f"CUDA Faster-Whisper load failed ({exc}); falling back to CPU.", scope="subtitle")
                device, compute_type = "cpu", "int8"
                model = _load_model(model_name, device, compute_type, cache_dir)
            else:
                raise

        seg_iter, info = model.transcribe(
            str(wav_path),
            language=lang_arg,
            vad_filter=False,
            word_timestamps=False,
        )
        detected_lang = getattr(info, "language", None) or (lang_arg or "en")
        lang_prob = getattr(info, "language_probability", None)
        lang_name, iso3 = language_display_and_iso3(detected_lang)
        total_dur = float(getattr(info, "duration", 0.0) or 0.0)

        if alog:
            if lang_arg is None:
                prob_txt = f" ({lang_prob * 100:.0f}%)" if lang_prob else ""
                alog.success(f"Language detected: {lang_name}{prob_txt}", scope="subtitle")
            else:
                alog.info(f"Using selected language: {lang_name}", scope="subtitle")

        cues = []
        last_pct = -1.0
        for idx, seg in enumerate(seg_iter, start=1):
            if cancel_event and cancel_event.is_set():
                raise ApiError(499, "cancelled", "Subtitle transcription cancelled.")
            text = (seg.text or "").strip()
            if not text:
                continue
            start_ts = format_srt_ts(float(seg.start))
            end_ts = format_srt_ts(max(float(seg.end), float(seg.start) + 0.05))
            cues.append(f"{len(cues) + 1}\n{start_ts} --> {end_ts}\n{text}\n")
            if total_dur > 0:
                pct = round(min(100.0, 100.0 * float(seg.end) / total_dur), 1)
                if pct - last_pct >= 5.0 or pct >= 99.0:
                    last_pct = pct
                    if on_progress:
                        on_progress({"pct": pct, "elapsed_s": round(time.monotonic() - t0, 1), "language": detected_lang})
                    if alog:
                        alog.progress(f"sub:{video_path.name}", f"Transcribing audio ({video_path.name}): {pct:.0f}%", pct=pct, scope="subtitle")

        srt_text = "\n".join(cues)
        if cues:
            val = validate_srt(srt_text)
        else:
            val = {"valid": True, "cues": 0}
            if alog:
                alog.warning(f"No speech segments detected in {video_path.name}; created empty SRT.", scope="subtitle")

        srt_out_path.parent.mkdir(parents=True, exist_ok=True)
        srt_out_path.write_text(srt_text, encoding="utf-8")
        elapsed = round(time.monotonic() - t0, 2)

        if alog:
            alog.finish(f"sub:{video_path.name}", f"Subtitle transcription completed ({len(cues)} cue(s) in {elapsed:.1f}s)", level="SUCCESS", scope="subtitle")
            alog.success(f"{srt_out_path.name} created ({len(cues)} cues).", scope="subtitle")

        return {
            "srt_path": str(srt_out_path),
            "filename": srt_out_path.name,
            "model": model_name,
            "device": device,
            "compute_type": compute_type,
            "language": detected_lang,
            "language_name": lang_name,
            "iso3": iso3,
            "language_probability": round(float(lang_prob), 3) if lang_prob else None,
            "cues": val["cues"],
            "elapsed_s": elapsed,
            "fallback_warning": warn,
        }
    finally:
        try:
            wav_path.unlink(missing_ok=True)
        except OSError:
            pass
