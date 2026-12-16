"""FFmpeg downscaling, stream/chapter/attachment preservation, MP4 fallback/export, and FFprobe diff verification."""
from __future__ import annotations

import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import time

from .errors import ApiError
from .media import inspect_video
from .subtitles_ai import (
    DEFAULT_MODEL,
    generate_srt_for_video,
    safe_srt_target,
    should_generate_subtitles,
)

VALID_TARGETS = ("144p", "240p", "360p", "480p", "540p", "720p", "1080p", "original")
VALID_PRESETS = ("ultrafast", "fast", "medium", "slow")
VALID_FORMATS = ("mkv", "mp4")

MP4_COMPATIBLE_AUDIO = {"aac", "mp3", "ac3", "eac3", "alac", "opus", "mp2", "flac"}
SUB_CODEC_TO_EXT = {
    "subrip": ".srt",
    "srt": ".srt",
    "ass": ".ass",
    "ssa": ".ssa",
    "webvtt": ".vtt",
    "hdmv_pgs_subtitle": ".sup",
    "dvd_subtitle": ".mks",  # preserve VobSub packets losslessly in Matroska sub container
    "mov_text": ".srt",
    "text": ".txt",
}


def parse_target_height(target: str | None) -> int | None:
    t = (target or "720p").lower().strip()
    if t not in VALID_TARGETS:
        raise ApiError(422, "invalid_params", f"Unsupported target resolution: {target}")
    if t == "original":
        return None
    return int(t[:-1])


def _copy_external_subtitles(item: dict, out_video_path: Path) -> list[str]:
    """Copy matched external subtitles (preserving folder/language suffixes) alongside out_video_path."""
    copied = []
    out_dir = out_video_path.parent
    out_stem = out_video_path.stem
    src_stem = Path(item["filename"]).stem

    seen = set()
    for sub in item.get("external_subtitles") or []:
        for key in ("abs_path", "companion_abs_path"):
            p_str = sub.get(key)
            if not p_str or p_str in seen:
                continue
            seen.add(p_str)
            src_sub = Path(p_str)
            if not src_sub.is_file():
                continue
            sub_name = src_sub.name
            if sub_name.lower().startswith(src_stem.lower()):
                suffix_part = sub_name[len(src_stem) :]
                dest_name = f"{out_stem}{suffix_part}"
            else:
                dest_name = sub_name
            dest = out_dir / dest_name
            if dest.resolve() != src_sub.resolve():
                shutil.copy2(src_sub, dest)
            copied.append(str(dest))
    return copied


def _export_mp4_sidecars(src_path: Path, src_probe: dict, out_video_path: Path, alog=None) -> tuple[list[str], list[str]]:
    """When outputting MP4, export embedded subtitle streams and MKV font attachments externally so nothing is dropped."""
    exported_subs = []
    exported_fonts = []
    out_dir = out_video_path.parent
    stem = out_video_path.stem

    for sub in src_probe.get("subtitle_tracks") or []:
        order = sub["order"]
        codec = (sub.get("codec") or "").lower()
        lang = sub.get("language") or "und"
        ext = SUB_CODEC_TO_EXT.get(codec, ".mks")
        dest = out_dir / f"{stem}.s{order}.{lang}{ext}"
        cmd = [
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
            "-i", str(src_path),
            "-map", f"0:s:{order}",
            "-c:s", "copy" if ext != ".srt" or codec in ("subrip", "srt") else "srt",
            str(dest),
        ]
        res = subprocess.run(cmd, capture_output=True, text=True)
        if res.returncode == 0 and dest.is_file():
            exported_subs.append(str(dest))
        else:
            # Fallback lossless Matroska subtitle sidecar if codec won't mux into raw extension
            mks_dest = out_dir / f"{stem}.s{order}.{lang}.mks"
            res2 = subprocess.run(
                ["ffmpeg", "-y", "-hide_banner", "-loglevel", "error", "-i", str(src_path), "-map", f"0:s:{order}", "-c:s", "copy", str(mks_dest)],
                capture_output=True,
                text=True,
            )
            if res2.returncode == 0 and mks_dest.is_file():
                exported_subs.append(str(mks_dest))
            elif alog:
                alog.warning(f"Could not export subtitle track #{order} ({codec}) cleanly.", scope="process")

    if src_probe.get("attachments"):
        fonts_dir = out_dir / f"{stem}_fonts"
        fonts_dir.mkdir(parents=True, exist_ok=True)
        subprocess.run(
            ["ffmpeg", "-y", "-hide_banner", "-loglevel", "error", "-dump_attachment:t", "", "-i", str(src_path)],
            cwd=str(fonts_dir),
            capture_output=True,
            text=True,
        )
        exported_fonts = [str(p) for p in sorted(fonts_dir.iterdir()) if p.is_file()]
        if not exported_fonts:
            fonts_dir.rmdir()

    if (exported_subs or exported_fonts) and alog:
        alog.info(
            f"Exported {len(exported_subs)} subtitle(s) and {len(exported_fonts)} font attachment(s) externally for MP4.",
            scope="process",
        )
    return exported_subs, exported_fonts


def verify_output_vs_source(src_probe: dict, out_path: Path, *, exported_subs: list[str], exported_fonts: list[str], ai_embedded: bool) -> dict:
    out_probe = inspect_video(out_path)
    src_audio = src_probe.get("audio_count", 0)
    out_audio = out_probe.get("audio_count", 0)
    src_subs = src_probe.get("subtitle_count", 0)
    out_subs = out_probe.get("subtitle_count", 0)
    src_att = src_probe.get("attachments_count", 0)
    out_att = out_probe.get("attachments_count", 0)

    expected_out_subs = src_subs + (1 if ai_embedded else 0) if out_path.suffix.lower() == ".mkv" else 0
    differences = []
    if out_probe["resolution"] != src_probe["resolution"]:
        differences.append(f"Resolution {src_probe['resolution']} -> {out_probe['resolution']}")
    if out_probe["container"] != src_probe["container"]:
        differences.append(f"Container {src_probe['container']} -> {out_probe['container']}")
    if src_audio != out_audio:
        differences.append(f"Audio tracks {src_audio} -> {out_audio}")
    if out_path.suffix.lower() == ".mkv" and out_subs != expected_out_subs:
        differences.append(f"Subtitle tracks {src_subs} -> {out_subs} (expected {expected_out_subs})")
    if ai_embedded:
        differences.append("Added 1 AI-generated subtitle stream")

    return {
        "verified": src_audio == out_audio and (out_path.suffix.lower() != ".mkv" or (out_subs == expected_out_subs and out_att == src_att)),
        "source_resolution": src_probe["resolution"],
        "output_resolution": out_probe["resolution"],
        "source_size_bytes": src_probe["size_bytes"],
        "output_size_bytes": out_probe["size_bytes"],
        "audio_preserved": src_audio == out_audio,
        "subtitles_preserved": (out_subs == expected_out_subs) if out_path.suffix.lower() == ".mkv" else (len(exported_subs) >= src_subs),
        "chapters_preserved": out_probe.get("chapters_count", 0) >= src_probe.get("chapters_count", 0),
        "attachments_preserved": (out_att == src_att) if out_path.suffix.lower() == ".mkv" else (len(exported_fonts) >= src_att),
        "differences": differences,
        "output_probe": out_probe,
    }


def _video_filter(src_probe: dict, target_h: int) -> str:
    w = int(src_probe["width"])
    h = int(src_probe["height"])
    scale_part = f"scale={target_h}:-2" if w < h else f"scale=-2:{target_h}"
    if src_probe.get("is_hdr"):
        return f"zscale=t=linear:npl=100,format=gbrpf32le,zscale=p=bt709,tonemap=hable:desat=0,zscale=t=bt709:m=bt709:r=tv,{scale_part},format=yuv420p"
    return f"{scale_part},format=yuv420p"


def _run_ffmpeg(cmd, name, dur_s, cancel_event, on_progress, alog):
    """One FFmpeg attempt with progress -> (returncode, stderr). stderr goes to a file so it can never
    fill a pipe and stall the encoder."""
    with tempfile.TemporaryFile(mode="w+", errors="replace") as errors:
        proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=errors, text=True)
        t_start = time.monotonic()
        try:
            for line in proc.stdout:
                if cancel_event and cancel_event.is_set():
                    break
                k, _, v = line.strip().partition("=")
                if k != "out_time_us" or dur_s <= 0:
                    continue
                try:
                    sec = int(v) / 1_000_000.0
                except ValueError:
                    continue
                pct = round(min(99.9, max(0.0, 100.0 * sec / dur_s)), 1)
                speed = sec / max(0.05, time.monotonic() - t_start)
                eta = round((dur_s - sec) / speed, 1) if speed > 0 and dur_s > sec else None
                if on_progress:
                    on_progress({"stage": "ffmpeg", "filename": name, "pct": pct, "speed_x": round(speed, 2), "eta_s": eta})
                if alog:
                    alog.progress(f"proc:{name}", f"Processing {name} — {pct:.0f}%", pct=pct, scope="process")
            if cancel_event and cancel_event.is_set():
                proc.terminate()
                proc.wait(timeout=5)
                raise ApiError(499, "cancelled", "Processing cancelled.")
            proc.wait()
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.wait()
            proc.stdout.close()
        errors.seek(0)
        return proc.returncode, errors.read()[-4000:]


def process_video_item(
    item: dict,
    config: dict,
    out_root: Path,
    work_dir: Path,
    *,
    nvenc_available: bool = False,
    cancel_event=None,
    on_progress=None,
    alog=None,
) -> dict:
    """Process one selected BatchItem through downscaling and optional Faster-Whisper AI subtitles."""
    src_path = Path(item["abs_path"])
    if not src_path.is_file():
        raise ApiError(404, "source_missing", f"Source file missing: {src_path.name}")

    src_probe = item.get("probe") or inspect_video(src_path)
    downscale_enabled = bool(config.get("downscale_enabled", True))
    target_height_str = (config.get("target_height") or "720p").lower()
    target_h = parse_target_height(target_height_str) if downscale_enabled else None

    preset = (config.get("preset") or "medium").lower()
    if preset not in VALID_PRESETS:
        raise ApiError(422, "invalid_params", f"Unsupported x264 preset: {preset}")
    crf = max(0, min(51, int(config.get("crf", 23))))
    use_nvenc = bool(config.get("use_nvenc", False))
    requested_fmt = (config.get("output_format") or "mkv").lower()
    if requested_fmt not in VALID_FORMATS:
        raise ApiError(422, "invalid_params", f"Unsupported output format: {requested_fmt}")

    # Check MP4 audio compatibility — never drop audio silently
    out_fmt = requested_fmt
    fallback_reason = None
    if requested_fmt == "mp4":
        bad_codecs = [
            t.get("codec") or "unknown"
            for t in (src_probe.get("audio_tracks") or [])
            if (t.get("codec") or "").lower() not in MP4_COMPATIBLE_AUDIO
        ]
        if bad_codecs:
            out_fmt = "mkv"
            fallback_reason = f"Audio codec ({', '.join(dict.fromkeys(bad_codecs))}) cannot be muxed into MP4; kept MKV container."
            if alog:
                alog.warning(f"{src_path.name}: {fallback_reason}", scope="process")

    # Determine whether video needs re-encoding (never upscale; skip if short side <= target)
    short_side = min(int(src_probe["width"]), int(src_probe["height"]))
    need_encode = bool(downscale_enabled and target_h is not None and short_side > target_h)
    if downscale_enabled and target_h is not None and short_side <= target_h and alog:
        alog.info(f"{src_path.name} is already <= {target_h}p ({src_probe['resolution']}); copying video stream without re-encoding.", scope="process")

    rel_path = Path(item.get("rel_path") or src_path.name)
    out_rel = rel_path.with_suffix(f".{out_fmt}")
    out_path = (out_root / out_rel).resolve()
    out_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_out = out_path.with_name(f".tmp.{out_path.name}")

    # Copy external subtitles alongside output before AI SRT naming so existing .srt files are never overwritten
    copied_ext_subs = _copy_external_subtitles(item, out_path)

    # Optional AI subtitle generation decision
    ai_cfg = config.get("ai_subtitles") or {}
    ai_mode = (ai_cfg.get("mode") or "off").lower()
    ai_model = (ai_cfg.get("model") or DEFAULT_MODEL).lower()
    ai_lang = (ai_cfg.get("language") or "auto").lower()
    ai_output_mode = (ai_cfg.get("output_mode") or "external_srt").lower()

    if requested_fmt == "mp4" and ai_output_mode == "embed_mkv":
        ai_output_mode = "external_srt"
        if alog:
            alog.warning("MKV subtitle embedding is unavailable for MP4 output; using External SRT.", scope="subtitle")

    run_ai, ai_reason = should_generate_subtitles(item, ai_mode)
    ai_result = None
    ai_srt_temp = None
    embed_ai = False

    if run_ai:
        if ai_output_mode == "embed_mkv" and out_fmt == "mkv":
            embed_ai = True
            srt_target = work_dir / f"{out_path.stem}.ai_embed.srt"
        else:
            srt_target = safe_srt_target(out_path, None if ai_lang == "auto" else ai_lang)

        def on_ai_p(p):
            if on_progress:
                on_progress({"stage": "ai_subtitles", "filename": src_path.name, **p})

        ai_result = generate_srt_for_video(
            src_path,
            srt_out_path=srt_target,
            work_dir=work_dir,
            model_name=ai_model,
            language=ai_lang,
            cache_dir=ai_cfg.get("cache_dir"),
            cancel_event=cancel_event,
            on_progress=on_ai_p,
            alog=alog,
        )
        if embed_ai:
            ai_srt_temp = Path(ai_result["srt_path"])

    # Export sidecars when outputting MP4
    exported_subs, exported_fonts = ([], [])
    if out_fmt == "mp4":
        exported_subs, exported_fonts = _export_mp4_sidecars(src_path, src_probe, out_path, alog=alog)

    # Single combined FFmpeg pass (handles downscale OR stream-copy + AI SRT embed cleanly in 1 pass!)
    cmd = ["ffmpeg", "-y", "-hide_banner", "-progress", "pipe:1", "-nostats", "-i", str(src_path)]
    if ai_srt_temp is not None:
        cmd.extend(["-i", str(ai_srt_temp)])

    cmd.extend(["-map", "0:v:0", "-map", "0:a?", "-map_chapters", "0"])
    if out_fmt == "mkv":
        cmd.extend(["-map", "0:s?", "-map", "0:t?"])
        if ai_srt_temp is not None:
            cmd.extend(["-map", "1:0"])

    # The video codec arguments are chosen per attempt, so keep their position and fill them in below.
    video_at = len(cmd)
    cmd.extend(["-c:a", "copy"])
    if out_fmt == "mkv":
        cmd.extend(["-c:s", "copy", "-c:t", "copy"])
        if ai_srt_temp is not None:
            new_sub_idx = len(src_probe.get("subtitle_tracks") or [])
            iso3 = ai_result["iso3"]
            lang_name = ai_result["language_name"]
            # Re-encode only the new SRT input if needed as srt/subrip cleanly inside MKV
            cmd.extend([
                f"-c:s:{new_sub_idx}", "srt",
                f"-metadata:s:s:{new_sub_idx}", f"language={iso3}",
                f"-metadata:s:s:{new_sub_idx}", f"title={lang_name} (AI Generated)",
            ])
            any_existing_default = any(t.get("default") for t in (src_probe.get("subtitle_tracks") or []))
            if any_existing_default:
                cmd.extend([f"-disposition:s:{new_sub_idx}", "0"])

    if out_fmt == "mp4":
        cmd.extend(["-movflags", "+faststart"])

    cmd.append(str(tmp_out))

    dur_s = float(src_probe.get("duration_s") or 0.0)
    if alog:
        op_desc = f"Downscaling {src_path.name} to {target_height_str}" if need_encode else f"Remuxing {src_path.name} (no upscale)"
        if ai_srt_temp is not None:
            op_desc += " + embedding AI subtitles"
        alog.info(op_desc, scope="process")

    def video_args(encoder):
        if encoder == "copy":
            return ["-c:v", "copy"]
        if encoder == "h264_nvenc":
            codec = ["-c:v", "h264_nvenc", "-preset", "p4", "-rc", "vbr", "-cq", str(crf), "-b:v", "0"]
        else:
            codec = ["-c:v", "libx264", "-preset", preset, "-crf", str(crf)]
        return codec + ["-vf", _video_filter(src_probe, target_h), "-pix_fmt", "yuv420p"]

    if not need_encode:
        encoder = "copy"
    elif use_nvenc and nvenc_available:
        encoder = "h264_nvenc"
    else:
        encoder = "libx264"
        if use_nvenc and alog:
            alog.warning("NVENC requested but unavailable; falling back to CPU libx264.", scope="process")

    encoder_fallback = None
    try:
        while True:
            full = cmd[:video_at] + video_args(encoder) + cmd[video_at:]
            returncode, err_text = _run_ffmpeg(full, src_path.name, dur_s, cancel_event, on_progress, alog)
            if returncode == 0:
                break
            if encoder != "h264_nvenc":
                raise ApiError(500, "ffmpeg_failed", f"FFmpeg failed ({returncode}): {err_text.strip()[-300:]}")
            encoder_fallback = err_text.strip()[-300:] or f"exit code {returncode}"
            encoder = "libx264"
            if alog:
                alog.warning(f"GPU encode failed for {src_path.name}; retrying on CPU: {encoder_fallback}", scope="process")
        tmp_out.replace(out_path)
    finally:
        if tmp_out.exists():
            tmp_out.unlink(missing_ok=True)
        if ai_srt_temp is not None and ai_srt_temp.exists():
            ai_srt_temp.unlink(missing_ok=True)

    verification = verify_output_vs_source(
        src_probe,
        out_path,
        exported_subs=exported_subs,
        exported_fonts=exported_fonts,
        ai_embedded=bool(ai_srt_temp is not None),
    )

    if alog:
        alog.finish(
            f"proc:{src_path.name}",
            f"{out_path.name} ready ({verification['output_resolution']}, {verification['output_size_bytes'] / 1048576:.2f} MB)",
            level="SUCCESS",
            scope="process",
        )

    external_outputs = list(copied_ext_subs) + list(exported_subs) + list(exported_fonts)
    if ai_result and not embed_ai:
        external_outputs.append(ai_result["srt_path"])

    return {
        "item_id": item.get("id"),
        "source_filename": src_path.name,
        "output_filename": out_path.name,
        "output_rel_path": str(out_path.relative_to(out_root)).replace("\\", "/"),
        "output_path": str(out_path),
        "external_files": [
            {"path": str(Path(p)), "rel_path": str(Path(p).relative_to(out_root)).replace("\\", "/")}
            for p in external_outputs
            if Path(p).is_file()
        ],
        "downscaled": need_encode,
        "encoder": encoder,
        "encoder_fallback_reason": encoder_fallback,
        "container_fallback_reason": fallback_reason,
        "verification": verification,
        "ai_subtitle": ai_result if run_ai else {"skipped": True, "reason": ai_reason},
    }
