# agy Neon High — all 46 refinements, before/after benchmark

Date: 2026-12-28. Branch: `feat/audit-optimizations`.
Driver: `agy --model gemini-4-neon-high --mode auto --dangerously-skip-permissions`,
split into small batches (review → hoisting → SABR hot path → transport/URL →
media/lexer → discovery/plan → capabilities/parsers → client/misc).

## Scope

All 46 one-file refinements from the Neon High review (`/tmp/agy-review.md`),
across 46 files: hoisted constant `Regex`/set allocations, single-`Url` parses,
growable-buffer body reads, lazy `firstNotNullOfOrNull` discovery, binary-search
caption lookup, single-resource fast path in `JvmMediaProcessor`, stored
`StateFlow` in `YouTubeSabrStreamingSession`, exhaustive `when` checks, and
small cleanups (registry snapshot, hedged-transport duplicate guard, etc.).
No public API or observable behavior changes.

## Benchmark method

`PipelineBenchmarkTest` (opt-in, `KMPYT_BENCHMARK=true`, 2 rounds, 56 cases →
112 rows). Before: commit `9ee1967`. After: all refinements applied.
Raw data: `raw/benchmark-before-agy-all.jsonl`, `raw/benchmark-after-agy-all.jsonl`.

## Results

| Metric | Before | After | Note |
|---|---|---|---|
| Rows | 112 | 112 | identical case set |
| Inspect p50 | 2,153 ms | 2,183 ms | +1.4%, within noise |
| Inspect p90 | 2,640 ms | 3,905 ms | network variance |
| Inspect mean | 2,224 ms | 2,578 ms | network variance |
| Total p50 | 5,022 ms | 5,595 ms | network variance |
| Client requests (mean) | 1.964 | 1.964 | unchanged |
| Errors | 0 | 0 | — |
| Selectable (mean) | 13.48 | 13.48 | unchanged |
| SABR / HLS rows | 14 / 58 | 14 / 58 | unchanged |
| Audio-only selections | 58 | 58 | unchanged |

## Interpretation

Wall-clock inspect/total times are dominated by network round-trips, so the
refinements show no measurable p50 change at this sample size — and no
regression in request count, coverage, or selection behavior. The wins are
allocation-level and per-call: constant `Regex`/set construction removed from
hot paths (captions, manifests, SABR packet handling, transport reads), one
`Url` parse instead of three per signed URL, and one disk copy instead of two
for single-resource downloads. A larger, repeated run would be needed to
separate code effects from network variance.

## Verification

Full suite after all refinements: `./gradlew :kmpyt:jvmTest --rerun-tasks`
→ **532 tests, 0 failures, 4 skipped**.
