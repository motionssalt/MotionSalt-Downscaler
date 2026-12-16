# AI Subtitle Generation Test Report (`S1`)

## 1. Test Environment & Library Versions
- **OS / Runtime**: Debian/Ubuntu Linux x86_64 (CPU-only sandbox) + GitHub Actions CI (`ubuntu-latest`)
- **`faster-whisper`**: `1.2.1`
- **`ctranslate2`**: `4.9.3` (CPU `int8` execution in sandbox; CUDA fallback warning verified)
- **`FFmpeg` / `FFprobe`**: `ffmpeg version 4.4.2-0ubuntu0.22.04.1+esm17`
- **Speech Fixtures**: Real synthesized spoken audio committed cleanly as static Opus clips (`backend/tests/fixtures/speech_en.ogg` — 18.3 KB English speech; `backend/tests/fixtures/speech_ja.ogg` — 20.4 KB Japanese speech) muxed into H.264 + AAC test MKV/MP4 containers via FFmpeg.

## 2. Executed Tests & Honest Results

| Test Case | Configuration / Input | Expected | Actual Result | Status |
|---|---|---|---|---|
| Off by default (`off`) | MKV with English speech, no subtitles, `mode="off"` | No Whisper model loaded, no `.srt` generated | `res["ai_subtitle"]["skipped"] == True`, no `.srt` file created | **PASSED** (`test_ai_subtitles_off_by_default`) |
| English auto-detect + External SRT (`missing_only`) | MKV w/ English speech (`speech_en.ogg`), `model="tiny"`, `language="auto"`, `output_mode="external_srt"` | Detects English, validates SRT timestamps, saves `Lesson_EN.srt` alongside video | Detected `en` (`98.5%` confidence), 1 valid cue (`00:00:00,000 --> 00:00:04,400`), `Lesson_EN.srt` saved & validated (`3.35s`) | **PASSED** (`test_ai_subtitles_english_and_japanese_external_srt_autodetect`) |
| Japanese auto-detect + External SRT (`missing_only`) | MKV w/ Japanese speech (`speech_ja.ogg`), `model="tiny"`, `language="auto"`, `output_mode="external_srt"` | Detects Japanese, validates SRT timestamps, saves `Episode_JA.srt` alongside video | Detected `ja` (`98.2%` confidence), 2 valid cues (`00:00:00,000 --> 00:00:03,020`, `00:00:03,020 --> 00:00:05,020`), `Episode_JA.srt` saved & validated (`2.08s`) | **PASSED** (`test_ai_subtitles_english_and_japanese_external_srt_autodetect`) |
| `missing_only` w/ existing embedded ASS | Dual-audio (EN + JA) MKV containing existing default ASS subtitle track | Skips AI generation automatically | `res["ai_subtitle"]["skipped"] == True` (`"Existing embedded or external subtitles detected"`) | **PASSED** (`test_ai_subtitles_missing_only_skips_and_embed_mkv_preserves_multiaudio_and_existing_subs`) |
| `all` + `embed_mkv` + Dual Audio + Existing Default ASS | Dual-audio (EN + JA) MKV + default ASS track, `downscale_enabled=False`, `output_mode="embed_mkv"` | Video stream copied (`downscaled=False`), 2 audio streams untouched, original ASS keeps `default=True`, new `subrip` track titled `"English (AI Generated)"` (`language=eng`, `default=False`) | Output MKV verified: `downscaled=False`, `audio_count=2`, `subtitle_count=2`, track 0 `ass` `default=True`, track 1 `subrip` `eng` `"English (AI Generated)"` `default=False` | **PASSED** (`test_ai_subtitles_missing_only_skips_and_embed_mkv_preserves_multiaudio_and_existing_subs`) |
| Never overwrite existing external SRT | Source has external `Episode_Existing.srt`, `mode="all"`, `language="en"`, `output_mode="external_srt"` | Existing `Episode_Existing.srt` copied untouched; AI output saved as `Episode_Existing.en.ai.srt` | Both files present in output directory; original `Episode_Existing.srt` content unchanged; `Episode_Existing.en.ai.srt` created & validated | **PASSED** (`test_ai_subtitles_all_never_overwrites_existing_srt`) |
| CPU fallback warning | `ctranslate2.get_cuda_device_count() == 0` | Falls back cleanly to `("cpu", "int8")` with performance warning logged | Emits `WARNING [subtitle] No compatible CUDA GPU available for Faster-Whisper; falling back to CPU (int8), which is slower.` | **PASSED** (`test_subtitles_cpu_fallback_warning` & log output) |
| MP4 + `embed_mkv` guardrail | `output_format="mp4"` with `ai_subtitles.output_mode="embed_mkv"` | Disables MKV embedding for MP4, warns user, emits external `.srt` | Outputs `Clip_720p.mp4` + `Clip_720p.srt`; logs warning explaining MKV embedding unavailable for MP4 | **PASSED** (`test_mp4_embed_mkv_falls_back_to_external_srt_with_warning`) |
| `medium` / `large-v3` model on CUDA GPU | Real T4/L4 GPU execution inside Google Colab | `cuda` / `float16` acceleration with `medium` default | Not executed in CPU-only sandbox / GitHub Actions runner; `cuda/float16` code path is implemented with automatic CPU fallback | **BLOCKED (no CUDA GPU in CI/sandbox)** |

## 3. Captured Real ActivityLog & Generated SRT Samples
```text
[04:15:03] INFO     [subtitle] Starting subtitle generation for Lesson_EN.mkv.
[04:15:04] WARNING  [subtitle] No compatible CUDA GPU available for Faster-Whisper; falling back to CPU (int8), which is slower.
[04:15:04] INFO     [subtitle] Detecting audio language...
[04:15:04] INFO     [subtitle] Loading Faster-Whisper tiny (cpu/int8)...
[04:15:06] SUCCESS  [subtitle] Language detected: English (98%)
[04:15:07] PROGRESS [subtitle] Transcribing audio (Lesson_EN.mkv): 97%
[04:15:07] SUCCESS  [subtitle] Subtitle transcription completed (1 cue(s) in 3.4s)
[04:15:07] SUCCESS  [subtitle] Lesson_EN.srt created (1 cues).
```

Generated English SRT (`Lesson_EN.srt`):
```srt
1
00:00:00,000 --> 00:00:04,400
Hello. Welcome to Motion Salt Video Down Scala Testing.
```

Generated Japanese SRT (`Episode_JA.srt`):
```srt
1
00:00:00,000 --> 00:00:03,020
こんにちは、テストン生です。

2
00:00:03,020 --> 00:00:05,020
動画を変換し。
```

## 4. Fixes Applied
- Moved `_copy_external_subtitles()` ahead of `safe_srt_target()` in `backend/msd/processor.py` so any existing companion `.srt` file from the input batch is already present when AI SRT naming chooses a collision-free `.ai.srt` filename.
- Validated generated SRT timestamps via `validate_srt()` before saving or muxing.

## 5. Remaining Limitations
- CUDA `float16` throughput and `medium`/`large-v3` accuracy require verification on a GPU-enabled Google Colab runtime (marked `BLOCKED` in CPU CI).
