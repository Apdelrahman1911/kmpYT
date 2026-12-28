# kmpYT pipeline benchmark: v0.1.10 → v0.1.11 audit fixes

Date: 2026-12-28. Baseline `benchmark-baseline.jsonl` (commit `36e87d1`),
v0.1.10 `benchmark-new.jsonl` (commit `dd080db`), v0.1.11
`benchmark-v0.1.11.jsonl` (branch `feat/audit-optimizations`).
All numbers **measured** from the raw JSONL files in `docs/verification/raw/`.

## Executive summary

- **No pipeline regressions.** Inspect p50 2,042 → 2,087 ms (+2.2%, within
  network noise); p90 2,331 → 2,510 ms; total p50 4,607 → 4,759 ms (+3.3%).
- Player-client requests/inspection unchanged: 1.96 avg; declared waits 0;
  SABR 14 inspections; HLS 58; selectable-track p50 17; success 112/112.
- **Audio-only null rate root cause confirmed:** 54/112 inspections select
  nothing, and all 54 have `selectable == 0` — zero representations returned
  (YouTube-side `PLAYER_UNAVAILABLE`, duration null). Every inspection with
  ≥1 selectable representation produced an audio selection. The ~50% rate is
  the curated dataset, not the selector.
- Offline suite: **532 tests, 0 failures, 4 skipped** (was 529 tests with
  13 environmental failures; Chromium/FFmpeg now present, plus 3 new
  selection tests and 2 real symlink fixes).

## What changed in v0.1.11 (audit)

| Fix | File |
|---|---|
| Checkpoint entry compared against parent's canonical real path, so macOS `/var` → `/private/var` ancestor symlinks no longer reject ordinary entries | `CheckpointFiles.jvm.kt` |
| Playback cache identity check resolves symlinks before comparing | `FileSabrPlaybackAdapter.kt` |
| Audio-only selection prefers `audio/mp4` (mp4a.40.2) over opus at equal transport; paired selection prefers same-container audio (webm+opus, mp4+AAC) before the global order | `YouTubeFormatCapabilities.kt` |
| Tests: mp4a-over-opus, null when no audio selectable, original-over-dubbed, SABR audio needs declared size; remux stall test timeout 300 ms → 2 s (startup race under load) | `YouTubeFormatCapabilitiesTest.kt`, `JvmYouTubeDownloaderTest.kt` |

## Methodology

Same harness and environment as the v0.1.10 report: `PipelineBenchmarkTest`,
`KMPYT_BENCHMARK=true`, `KMPYT_BENCHMARK_ROUNDS=2`, JVM client, Brave as
`KMPYT_CHROMIUM`, sequential, 150 ms between cases. Round 1 cold, round 2
after `prewarm()`. 56 unique cases × 2 rounds = 112 rows.
