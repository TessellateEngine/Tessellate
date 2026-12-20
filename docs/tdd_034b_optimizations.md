# TDD-034b: Proposed Optimizations Record

**Status:** Proposed — gated OFF by default until TDD-034a benchmark confirmation  
**Predecessor:** TDD-034a (Startup & Rendering Instrumentation)  
**Audit revision:** `9e791c`

---

## 0. Already-Covered Audit Items (not re-proposed)

- **Framebuffer management:** Normal rendering shares the active framebuffer across chunk, entity, hitbox, hand, and UI passes; no redundant switches.
- **Entity texture grouping:** `EntityRenderer.prepareVisibleEntitiesGrouped()` sorts by resolved texture handle.
- **UI state batching:** `UiBatchRenderer` tracks textured/solid/white/nearest/HSL and flushes on state change.
- **Glyph metadata caching:** `BitmapFontRenderer.glyphMap` caches atlas/UV/width/height.
- **Chunk staging pool:** `NativeBufferPool` preallocated direct buffers with deferred reclamation (1/tick Flood GC).
- **Diagnostic HUD bitmap cache:** `TexturedUiRenderer.hudBitmapDirty` gates regeneration.

---

## 1. Confirmed Gaps (implemented behind gated flags, OFF by default)

### 1.1 Occlusion Culling (chunk-level + face-level)
- **Design:** Hierarchical Z-buffer (`HiZDepthPyramid`) storing conservative max depth per 2×2 mip tile, with `CONSERVATIVE_DEPTH_FALLBACK` (extra depth margin) if Hi-Z is unsupported or produces visible popping/missing geometry. Transparent and cutout passes skip aggressive culling to preserve rendering order.
- **Player/testing setting:** `occlusionDepthPrePass` — `false` (default): `HIERARCHY_FROM_EXISTING_DEPTH` (no extra pass); `true`: `DEPTH_PRE_PASS` (testing).
- **Flag:** `GameSettings.enableOcclusionCulling = false` (gated off).
- **Pass criteria:** Measurable reduction in draw calls / chunks drawn / frame time p50/p95 with zero visible popping or missing geometry on the reproducible test scene.
- **Status:** `PENDING_BENCHMARK`

### 1.2 Rendering Frequency Reduction (Exordium-style)
- **Design:** `UiFrequencyController` classifies elements as `STATIC` (cached geometry; rebuilt on **any** producing state change — never keyed solely on unchanged text), `SLOW_CHANGING` (decoupled HUD interval), or `DYNAMIC` (always rebuilt every frame). UI tick accumulator is completely decoupled from world ticks.
- **Player setting:** `hudFrequencyHz` (10 / 15 / 20 / 30 / 60 Hz; default 20 Hz).
- **Flag:** `GameSettings.enableUiFrequencyDecoupling = false` (gated off).
- **Pass criteria:** Measurable UI CPU/GPU time reduction with zero stale dynamic elements.
- **Status:** `PENDING_BENCHMARK`

### 1.3 FastBoot (class prefetching)
- **Design:** `FastBootPrefetcher` loads classes via `Class.forName(name, false, loader)` (never executes static initializers; skips Activity/GL/audio classes). Uses a single `NORM_PRIORITY` daemon worker and never blocks critical startup. Scheduling policy respects `NORMAL`, `HEAVY_CPU`, `MEMORY_PRESSURE`, `THERMAL_PRESSURE`, and `SHUTDOWN` (immediate cancel). Independent `FastBootAdapter` implementations for Android ART (`AndroidFastBootAdapter`) and desktop JVM (`DefaultJvmFastBootAdapter`).
- **Catalog:** Persisted to `filesDir/fastboot_catalog.txt` (`FastBootCatalogStore`), reused across launches, resettable from Debug Settings (`Debug.resetFastBootCatalog`) to force re-benchmark on next launch.
- **Flag:** `GameSettings.enableFastBootPrefetch = false` (gated off).
- **Pass criteria:** Measurable cold-start reduction to first frame and ready without regressing memory or thermal behavior.
- **Status:** `PENDING_BENCHMARK`

### 1.4 Text Layout Caching
- **Design:** `TextLayoutCache` bounded LRU (default cap **512 entries**) mapping `(text, fontVersion, scaleKey, atlasVersion)` → `CachedTextLayout` (positioned glyph list + static geometry marker). Invalidates on font, scale, or atlas change. Dynamic text is **not cached by default** and becomes cacheable only after remaining unchanged for **5 000 ms** (5 seconds). Kerning is out of scope for the current monospace default font.
- **Flag:** `GameSettings.enableTextLayoutCache = false` (gated off).
- **Pass criteria:** Measurable reduction in CPU text layout/push time per frame with identical visual output.
- **Status:** `PENDING_BENCHMARK`

---

## 2. Partial-Gap Investigations

### 2.1 Chunk `glBufferSubData`
- **Finding:** Staging is pooled (`NativeBufferPool`), but `ChunkMesh` uploads recreated buffers via `glBufferData`.
- **Design:** `ChunkBufferUploadTracker` tracks per-pass allocated capacity and last uploaded byte size. When `subDataUploadEnabled = true`, rebuilds fitting within current capacity use `glBufferSubData`; larger rebuilds allocate with dynamic capacity growth (`1.5x` factor, min `1024` bytes) and upload via `glBufferSubData`.
- **Flag:** `GameSettings.enableChunkSubDataUpload = false` (gated off).
- **Pass criteria:** Measurable reduction in upload time/cost in rebuild-heavy scenes (placing/breaking blocks) with no artifacts.
- **Status:** `PENDING_BENCHMARK`

### 2.2 Global State Sorting Across Passes
- **Finding:** Chunks, entities, and UI already batch within their own pass (`WorldRenderer`, `EntityRenderer.prepareVisibleEntitiesGrouped()`, `UiBatchRenderer`).
- **Investigation & Up-Front Decision Rule:** Cross-pass sorting mixes incompatible shaders (Early-Z/opaque/cutout/translucent chunk shaders vs entity shader vs 2D UI shader), breaks painter/depth ordering rules (especially transparent/cutout and UI overlays), and adds CPU sort overhead every frame.
- **Evaluator:** `OptimizationBenchmarkEvaluator.evaluateGlobalStateSorting(...)` rejects automatically if `shaderOrOrderBreaks > 0` or if improvement is `< 2.0%`.
- **Current Verdict:** `REJECTED` (not implemented; existing per-pass batching retained unless a future device benchmark proves >= 2.0% win with zero shader/order breaks).

---

## 3. Reproducible Benchmark Plan (tied to TDD-034a)

All evaluations pull baseline telemetry from `TessellateEngine.captureBenchmarkSnapshot()` (`BenchmarkTelemetryProvider`):
- **Workload (`BenchmarkWorkloadSpec`):** fixed seed (`1337`), fixed starting pose `(0.0, 72.0, 0.0)`, fixed camera path (`120` steps), fixed entity count (`24`).
- **Recorded Metrics:** frame time p50/p95/p99, draw calls (when exposed), GPU upload bytes/time, startup time to first frame & ready, UI frame time (Refresh Chronos), 3-way memory (`on-heap`, `off-heap`, Android `PSS` + `RSS` — never summed).
- **Gate:** No optimization flag flips to `true` by default without recorded benchmark confirmation matching its pass criterion.
