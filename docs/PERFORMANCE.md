# Download performance investigation (audit item 1)

## What was and was not measured
| Claim | Status |
|---|---|
| "Webtor downloads 1 GB in under 10 s" | Not verified. Webtor is a hosted torrent-to-HTTP streaming service; its speed depends on cached/seeded torrents and its own servers. No evidence was gathered here, so no Webtor-like speed is promised. |
| "This app takes ~40 min for 1 GB through Colab" | Not reproducible here: there is no Colab runtime in the build sandbox. 1 GB in 40 min is about 0.43 MB/s, which is far below any datacenter link, so the limit is the source (few or slow torrent peers, or a throttled host) or the tunnel, not Colab's NIC. |
| Whether more connections help | Measured, see below. |

## Measurements (all real runs, raw output in `ci-logs` branch and `scripts/`)
1. Local emulation, `scripts/download_bench.py`, 48 MB file, the real `fetcher.download_url`, loopback server capping each connection:
   - Per-connection cap 8 MB/s, no link cap: 1 conn 8.0, 2 conn 16.0, 4 conn 32.0, 8 conn 63.6, 16 conn 124.1 MB/s.
   - Per-connection cap 8 MB/s, link cap 12 MB/s: 1 conn 8.0, then 12.0 for 2, 4, 8 and 16 connections.
   - Meaning: segmented range downloading helps when the host throttles per connection, and does nothing once the link or source is the limit. This is an emulation on loopback, not a real host.
2. GitHub-hosted runner to cdn.kernel.org (134 MB file, workflow `platform-probe`, run 49777052352): 1 conn about 183 MB/s, 8 conn about 650-670 MB/s. Transfers lasted 0.2-0.7 s, so this shows a datacenter link with a fast CDN, not sustained throughput; a CDN cache may inflate it.
3. Earlier (run 49722773836, GitHub runner to Cloudflare quick tunnel): median MB/s 1 conn 94.0, 2 conn 82.3, 4 conn 72.1, 8 conn 87.1. Variance between rounds was larger than the differences, so no multi-connection benefit was shown on the tunnel path.

## Findings by suspected cause
- Proxied through Colab: files are downloaded by Colab directly from the source (`fetcher.py`), not relayed through another service. The phone downloads results from Colab through the tunnel, which is a second hop and was measured above.
- Connection reuse, parallel and chunked download: already implemented (`_download_segmented`, up to 16 ranges with resume, used when the server reports `Accept-Ranges` and the file is at least `MIN_SPLIT_BYTES`). Servers that ignore Range fall back to a single stream, which is sequential by necessity.
- Torrent speed: depends on swarm health. Libtorrent settings cannot create peers that do not exist. Selective priorities (only chosen videos) already avoid downloading unneeded data.
- Disk I/O: Colab local disk is not the bottleneck at sub-MB/s rates; segment writes go to a `.part` file and the integrity gate checks size before the file reaches the processor.
- Displayed speed: progress, speed and ETA come from bytes actually received (`_emit_progress`); the percentage is `None` (indeterminate) when the total size is unknown, so nothing is invented.

## Realistic expectations
Speed is bounded by min(source, peers, Colab egress, tunnel, phone network). The app removes avoidable idle time (downloads overlap with processing, see `docs/ARCHITECTURE_AUDIT.md`) but cannot make a slow source fast. A before/after benchmark against a real slow source on real Colab is NOT RUN (no Colab in CI). Victor can compare the first download in the app log against the same link in a browser.
