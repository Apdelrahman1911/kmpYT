# kmpYT pipeline benchmark: TVHTML5-first baseline vs VISIONOS-first early-exit

Date: 2026-12-28. Baseline commit `36e87d1` (harness + raw data on `bench/baseline`);
new pipeline on `feat/visionos-first-early-exit`. All numbers below are **measured**
from `docs/verification/raw/benchmark-{baseline,new}.jsonl` unless marked *estimate*.

## Executive summary

- **Declared source waits: 29 → 0** across 112 inspections (15+14 → 0+0). VISIONOS
  responses in this sample never declared a pre-roll wait; TVHTML5 did.
- **Player-client requests per inspection: 2.47 → 1.96 avg (−21%)**.
- **Inspection p50: 2,357 → 2,042 ms (−13.4%)**; p90 2,988 → 2,331 ms (−22%); p99 3,705 → 2,686 ms (−27.5%).
- **Total (inspect + audio-inspect + plan) p50: 5,100 → 4,607 ms (−9.6%)**.
- **Success: 112/112 → 112/112**; selectable-track p50 unchanged (17).
- **SABR presence: 1 → 14 inspections** (VISIONOS more often returns a SABR contract).
- No regressions in the offline suite: 529 tests, 13 failures, 4 skipped — identical
  count on baseline and new (all 13 need Chromium/FFmpeg, absent in this sandbox).

## Old vs new architecture

| Aspect | Baseline | New |
|---|---|---|
| Default profile order | TVHTML5 → VISIONOS | **VISIONOS → TVHTML5** |
| Availability merging | Longest wait across **all** transports | Longest wait **per transport** |
| Early exit | Only when no alternatives requested | When a complete progressive selection exists |
| Desktop program store | None (re-download ~3 MB each cold start) | `FileYouTubePlayerProgramStore` in temp dir |
| Duration-less responses | No diagnostic | `DURATION_NOT_PROVIDED` diagnostic |

Unchanged deliberately: one visitor context per inspection, hedged watch/player
reads (≤2 attempts), program cache lease, 300 s wait cap, `requiresAuthorization`
stop, 401/403/429 stop, original-audio-first selection, no invented URLs.

## Methodology and environment

- Harness: `PipelineBenchmarkTest` (opt-in `KMPYT_BENCHMARK=true`), JVM client,
  `KMPYT_BENCHMARK_ROUNDS=2`. Round 1 = fresh client (cold in-memory program cache);
  round 2 = same client after `prewarm()` (warm). Sequential, 150 ms between cases.
- 56 unique cases (kind × video ID), duplicated across kinds only where listed:
  music 12, long-form 12, shorts 8, live 6, restricted 6, multi-audio 6, manifest 6.
  Categories are *expected* kinds; the harness records observed transports,
  diagnostics and waits, so mis-classified cases are visible in the raw data.
- Per case: `inspect()`, `inspectAudio()`, audio-only `select()` + `playbackPlan()`.
  No media bytes are requested; no signed URLs or response bodies are recorded.
- Environment: macOS arm64, JDK 21.0.11, Node 24.12.0, no Chromium/FFmpeg, network
  to youtube.com reachable. CPU/memory/network consumption: **not measured** (no
  profiler attached) — do not read improvements into this.

## Before / after

| Metric (all rounds) | Baseline | New | Δ |
|---|---|---|---|
| Inspections | 112 | 112 | — |
| Success rate | 100% | 100% | — |
| Inspection p50 / p90 / p99 | 2,357 / 2,988 / 3,705 ms | 2,042 / 2,331 / 2,686 ms | −13.4% / −22% / −27.5% |
| Audio-inspect p50 | 2,694 ms | 2,673 ms | −0.8% (noise) |
| Total p50 | 5,100 ms | 4,607 ms | −9.6% |
| Client requests avg | 2.47 | 1.96 | −21% |
| Inspections with wait ≥ 1 s | 29 | 0 | −100% |
| Inspections with SABR | 1 | 14 | +13 |
| Inspections with HLS pointer | 57 | 58 | — |
| DASH pointers | 0 | 0 | — |
| Audio-only selection found | 57 | 58 | — |
| Selectable tracks p50 | 17 | 17 | — |

Cold vs warm (new): inspect p50 2,070 → 1,981 ms (−4.3%); client requests identical
(1.96). Warm benefit is small because the in-memory program cache already served
most cases and the persistent store only matters across process restarts.

Per kind (all rounds, inspect p50): music 2,616 → 2,121 ms; multi-audio 2,743 → 2,236 ms;
manifest 2,322 → 2,096 ms; long-form 2,172 → 1,943 ms; shorts 2,604 → 1,981 ms;
live 1,851 → 1,894 ms (+2.3%, noise); restricted 1,827 → 1,965 ms (+7.6%, noise;
small sample, waits were already rare).

## Regressions and failed cases

None in inspection success. Two pre-existing quirks, unchanged:
1. Audio-only `select()` returns null for ~half of cases (downloadProblem filter) —
   identical counts before/after; not introduced by this change.
2. `SABR_UMP_UNSUPPORTED` appears when a SABR endpoint lacks a complete `n` transform;
   the progressive catalogue still covers playback.

## Remaining limitations and risks

- Live/premiere handling is diagnostic-only: `DURATION_NOT_PROVIDED` flags it, but
  there is still no dedicated HLS playback path; static SABR/progressive remain
  duration-gated by design.
- Waits are per-transport now; a SABR track can still inherit a slower SABR track's
  wait from the same profile — session consistency was kept over micro-optimisation.
- No CPU/memory/network measurements; no Android/iOS device runs in this pass.
- One network sample per case per round; p50s are stable across kinds but a second
  network day could move them by ~10%.

## Reproduction

```sh
KMPYT_BENCHMARK=true KMPYT_BENCHMARK_ROUNDS=2 \
  KMPYT_BENCHMARK_BRANCH=new ./gradlew :kmpyt:jvmTest \
  --tests 'dev.kmpyt.benchmark.PipelineBenchmarkTest' --no-daemon --no-build-cache
# raw JSONL: kmpyt/build/reports/benchmark/<branch>.jsonl
```

## Final recommendation

Adopt the new pipeline. Every claimed improvement above is in the raw data;
the only risk accepted is the per-transport wait semantics (covered by
`SharedSourceAvailabilityTest`). Veyra should refresh from `source-v0.1.10` once
tagged. Live handling and CPU/memory profiling are follow-ups, not blockers.
