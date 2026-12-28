# agy Neon High — architectural fixes (Neon findings), before/after

Date: 2026-12-28. Branch: `feat/audit-optimizations`.
Driver: `agy --model gemini-4-neon-high --mode auto --dangerously-skip-permissions`.
Baseline: commit `1e0e7af` (all 46 allocation refinements, `after-agy-all` run).
Raw data: `raw/benchmark-after-agy-arch.jsonl` vs `raw/benchmark-after-agy-all.jsonl`.

## Changes

1. **Deferred player-program load** (`YouTubeResponseExtractor`): when public
   progressive alternatives are requested, the initial watch parse no longer
   downloads/compiles `base.js`; program loading happens on client replies if
   transforms are still needed.
2. **Negative cache** (`YouTubePlayerProgramLoader`): deterministic rejections
   (`PLAYER_PROGRAM_TOKEN_LIMIT`, `PLAYER_CONTEXT_STRUCTURE_UNSUPPORTED`) are
   remembered per `(url, binding)`; transient failures are not cached.
3. **inspectAudio early-exit**: `options.audioOnly` accepts any usable
   progressive AUDIO track as complete instead of requiring
   `all { role == AUDIO }` (falsified by the HLS `MUXED` manifest pointer).
4. **Terminal ERROR short-circuit**: `playabilityStatus.ERROR` emits
   `PLAYER_TERMINAL_ERROR`; extraction returns immediately and oEmbed is skipped.
5. **Session visitorData reuse** (`YouTubeInspectionResolver`): last observed
   WEB contract is cached; a failed watch fetch falls back to a client-only
   public-client extraction, and a failed discovery reuses the cached contract.
6. **Dedup**: `observed` passed into the extractor (no double discovery);
   `YouTubePublicMetadata.fromHtml()` skipped when all four fields are present.

## Results (112 rows, 2 rounds)

| Metric | Before (1e0e7af) | After | Change |
|---|---|---|---|
| Inspect p50 | 2,183 ms | 1,178 ms | −46% |
| Inspect mean | 2,578 ms | 1,147 ms | −55% |
| Total p50 | 5,595 ms | 2,463 ms | −56% |
| Total mean | 5,644 ms | 2,335 ms | −59% |
| Audio inspect p50 | 2,887 ms | 1,212 ms | −58% |
| Client requests (mean) | 1.964 | 0.625 | −68% |
| Playable inspect p50 | 2,481 ms | 1,388 ms | −44% |
| Unavailable inspect p50 | 1,969 ms | 699 ms | −64% |
| Errors | 0 | 0 | — |
| SABR / HLS rows | 14 / 58 | 14 / 58 | unchanged |

## Verification

Full suite: `./gradlew :kmpyt:jvmTest --rerun-tasks` → **548 tests, 0 failures, 4 skipped**.
