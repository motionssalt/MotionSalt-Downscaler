# Torrent Implementation Test Report (`T1`)

## 1. Test Environment & Library Versions
- **OS / Runtime**: Debian/Ubuntu Linux x86_64 sandbox (Python 3.11.2, FastAPI 0.168.1, pytest 9.2.0) + GitHub Actions CI (`ubuntu-latest`)
- **`libtorrent`**: `2.1.3.0` (`python-libtorrent` binary wheels)
- **`FFmpeg` / `FFprobe`**: `ffmpeg version 4.4.2-0ubuntu0.22.04.1+esm17`
- **Local Test Topology**: Two isolated `libtorrent.session` instances on loopback (`127.0.0.1`) — an authentic BitTorrent seeder (`seed_root`) and the `TorrentManager` leecher inside `msd.context.Context` via `fastapi.testclient.TestClient`, connected over TCP (`add_peer`) without mocked torrent internals.

## 2. Test Torrent Creation Method
Programmatic real BitTorrent creation via `lt.file_storage`, `lt.add_files`, `lt.create_torrent(..., piece_size=16384)`, and `lt.set_piece_hashes`:
- `AnimePack/Episode_01.mkv` (1280x720 H.264 + AAC, generated via FFmpeg `testsrc2` + `sine`)
- `AnimePack/Episode_02.mkv` (960x540 H.264 + AAC)
- `AnimePack/Episode_03_Unwanted.mkv` (640x360 H.264 + AAC)
- `AnimePack/Episode_01.en.srt` (external subtitle matching Episode 01)
- `AnimePack/Episode_02.jpn.ass` (external subtitle matching Episode 02)
- `AnimePack/notes_unwanted.txt` (~28 KB unrelated release notes)
- Bencoded `.torrent` bytes and `lt.make_magnet_uri(ti)` generated from the same `torrent_info`.

## 3. Executed Tests & Honest Results

| Test | Description | Expected | Actual Result | Status |
|---|---|---|---|---|
| Policy Gate | Upload `.torrent` or submit magnet without `torrent_ack=true` | HTTP 403 `torrent_ack_required` | HTTP 403 `{"error":{"code":"torrent_ack_required"}}` | **PASSED** (`test_real_torrent_file_selective_download_progress_and_logger`) |
| Test 1: `.torrent` input | Upload `.torrent` via `POST /api/v1/inputs/torrent/upload`, inspect files | Metadata ready, 6 files listed, 3 videos + 2 subs + 1 other classified | All 6 real files listed (`.pad/` v2 pad files filtered), 3 videos, 2 subs, 1 other, priority initialized to `0` | **PASSED** (`test_real_torrent_file_selective_download_progress_and_logger`) |
| Test 2: Magnet input | Submit `magnet:?xt=...` via `POST /api/v1/inputs/torrent/magnet`, timeout on 1.2s with 0 peers, then `retry_metadata` + connect seeder | Transitions `resolving_metadata` -> `metadata_timeout` -> `awaiting_selection` with all 6 files; selective download matches SHA-256 | Timed out cleanly at 1.2s; BEP-9 metadata succeeded on retry; `Episode_01.mkv` downloaded to 100% with matching SHA-256 | **PASSED** (`test_real_magnet_metadata_timeout_retry_and_cancel`) |
| Test 3: Selective download | Select `Episode_01.mkv` & `Episode_02.mkv` (`priority=4`), keep `Episode_03_Unwanted.mkv` & `notes_unwanted.txt` at `priority=0` | Selected 2 videos + 2 matching subtitles download (SHA-256 identical); unselected files stay excluded (`0` priority) | Selected total `3,309,457` bytes downloaded cleanly (`100.0%`), byte-identical SHA-256 on all 4 selected files; `Episode_03_Unwanted.mkv` & `notes_unwanted.txt` never created on disk (`ep3_exists=False`, `notes_exists=False`), excluded from `/import` batch | **PASSED** (`test_real_torrent_file_selective_download_progress_and_logger`) |
| Test 4: Real progress tracking | Poll `/api/v1/inputs/torrent/{tid}` during transfer | Overall %, per-file %, real speed, real bytes, dynamic ETA | Real `libtorrent` `file_progress()` + `total_wanted_done` / `total_wanted` observed; reached `100.0%` at `3,309,457 / 3,309,457` bytes in `2.1s` | **PASSED** (`test_real_torrent_file_selective_download_progress_and_logger`) |
| Test 5: Clean Download Logger | Poll `/api/v1/activity`, `/export`, `/clear`, inject secret | Chronological timestamps, `INFO`/`PROGRESS`/`SUCCESS`, deduplicated progress updates, secret redaction | Chronological order verified, `INFO`/`SUCCESS`/`PROGRESS` present, `github_pat_FAKE...` & Bearer token scrubbed from exported logs, Clear empties log | **PASSED** (`test_real_torrent_file_selective_download_progress_and_logger`) |
| Test 6: Q4 Inspect & Q5 Processing | `POST /import` -> `/api/v1/batches/{bid}` -> `POST /api/v1/jobs` downscale to 480p MKV | FFprobe detects 1280x720 + external `.en.srt`; FFmpeg outputs `854x480`, preserves audio + retains `.en.srt` | FFprobe reported `1280x720` + 1 external sub; FFmpeg output verified `854x480`, `audio_preserved=True`, `subtitles_preserved=True`, `Ep01.en.srt` retained alongside output | **PASSED** (`test_torrent_to_q4_inspect_to_q5_downscale_end_to_end_and_failure_resilience`) |
| Test 7a: Pause / Resume / Cancel | Pause & resume active torrent mid-transfer; cancel active magnet torrent | State transitions `downloading -> paused -> downloading -> completed`; cancelled magnet reaches `cancelled` cleanly | Pause/resume succeeded & finished byte-identical SHA-256; cancelled magnet reached `cancelled` cleanly | **PASSED** (`test_torrent_real.py`) |
| Test 7b: Android session reconnect & state persistence | Persist session / host / job metadata across process restart & network drop | Saved session + job resume cleanly via Robolectric / JUnit harness | Covered by Android `SessionSurvivalTest` & `ReconnectTest` passing in CI (`run 49715269656`) | **PASSED (CI harness)** |
| Test 7c: Real Google Colab runtime + public swarm DHT/tracker | Connect live public swarm inside managed Google Colab session & observe Android foreground notification with screen off | End-to-end live internet torrent over managed Colab runtime & physical phone screen-off | Not executed in sandbox (no interactive Google Colab runtime / public BitTorrent tracker swarm reachable in isolated test runner, plus Google Colab FAQ explicitly restricts torrenting on free/managed runtimes) | **BLOCKED (external runtime/device required)** |

## 4. Captured Real ActivityLog Output (Sample Torrent Session)
```text
[04:15:01] INFO     [torrent] Torrent added: sample.torrent
[04:15:01] SUCCESS  [torrent] Metadata retrieved: AnimePack
[04:15:01] INFO     [torrent] Found 3 video file(s) and 2 subtitle file(s).
[04:15:01] INFO     [torrent] Selected 2 video(s) (4 total file(s)).
[04:15:01] INFO     [torrent] Downloading selected torrent files...
[04:15:01] PROGRESS [torrent] Episode_01.en.srt — 0%
[04:15:01] PROGRESS [torrent] Episode_01.mkv — 0%
[04:15:03] SUCCESS  [torrent] Episode_01.en.srt downloaded
[04:15:03] SUCCESS  [torrent] Episode_01.mkv downloaded
[04:15:03] SUCCESS  [torrent] Episode_02.jpn.ass downloaded
[04:15:03] SUCCESS  [torrent] Episode_02.mkv downloaded
[04:15:03] SUCCESS  [torrent] Torrent selection downloaded: AnimePack
```

## 5. Issues Found & Fixes Applied During Implementation
1. **BitTorrent v2 `.pad/<size>` entries**: `lt.create_torrent` includes padding files (`flag_pad_file`). Without filtering them, file indices drifted vs visible rows. Fixed in `TorrentManager._populate_metadata` by keeping `_num_raw_files` for `file_priorities()` while stripping pad files from `files` and indexing via `by_index`.
2. **Low `upload_rate_limit` bottlenecking BitTorrent control traffic**: Initially setting `upload_rate_limit: 1024` (1 KB/s) choked BitTorrent `REQUEST`/`HAVE` control messages, capping loopback download speed to ~34–48 KB/s. Raised `upload_rate_limit` to `131072` (128 KB/s) while auto-pausing immediately at 100% completion (`0.0s` seeding), restoring full speed (`3.31 MB` in `2.1s`).
3. **Unknown HTTP Content-Length**: Updated HTTP downloader in `sources.py` to emit `pct=None` instead of fabricating percentages when a server omits `Content-Length`.
4. **Metadata retry timeout**: Short test timeouts left subsequent `retry_metadata` calls stuck at `1.2s`; added optional `metadata_timeout_s` parameter on `retry_metadata`.

## 6. Remaining Limitations
- Google Colab Terms/FAQ restrict using managed runtimes for BitTorrent/file-serving; users must explicitly acknowledge the policy warning in the app before torrent mode unlocks.
- Live public DHT/tracker connectivity and Android physical phone screen-off foreground notification soak tests must be executed on Victor's Android device (`docs/DEVICE_ACCEPTANCE.md`).
