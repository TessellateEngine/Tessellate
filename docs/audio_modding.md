# Tessellate Audio Modding Reference (TDD-033)

This document describes the `audio.*` and `mod.*` LuaKT APIs, permission requirements, handle scoping rules, engine mod discipline, and Android audio backend behavior.

## Platform Support & Backend Limitations

`OboeAudioFramework` selects and reports the active audio API via runtime detection (`getAudioApi()`), rather than hardcoding behavior off `Build.VERSION.SDK_INT`:

| Android API | Expected Backend | Support Status |
|---|---|---|
| 24–26 | OpenSL ES | Untested / best effort |
| 27+ | AAudio | Official target |

### Backend-specific limitations

- **LatencyTuner:** Runs only on AAudio streams. Skipped on OpenSL ES. `ErrorUnimplemented` from `LatencyTuner` is treated as an unsupported tuning hook rather than an audio failure.
- **Stream recreation:** AAudio provides explicit disconnection callbacks that trigger automatic stream recreation. OpenSL ES lacks equivalent disconnection notifications; recreation relies on route-change events on a best-effort basis.
- **Sample rate:** `OboeAudioFramework` queries the actual opened stream sample rate and `framesPerBuffer` from the hardware stream instead of assuming 48 kHz. `AudioMixer` mixes directly at the negotiated rate to avoid double-resampling.

## Handle Scoping Rule

Every `SoundHandle` returned by `audio.playSound`, `audio.playSoundAt`, `audio.playLoop`, or `audio.playMusic` is **mod-scoped** (`ownerModId` set authoritatively by the engine at creation time).

By default:
- `audio.stopSound(handle)` works only on handles owned by the calling mod.
- `audio.stopLoop(handle)` works only on handles owned by the calling mod.
- `audio.updateLoop(handle, options)` works only on handles owned by the calling mod.
- `audio.isPlaying(handle)` works only on handles owned by the calling mod.
- `audio.getActiveSounds()` returns only the calling mod's active handles.

Passing another mod's handle without cross-mod permission throws `Permission Denied: handle does not belong to this mod.`.

Cross-mod inspection (`audio.getAllActiveSounds()`) and cross-mod handle control require the humiliation-tier content permission:

```text
audio.pleaseNitrousIWantToMurderOtherModsSounds
```

This permission grants cross-mod handle visibility/control only — it does not grant filesystem access or engine-tier audio privileges.

## Permissions

### Content Mod Audio Permissions

| Permission | Scope |
|---|---|
| `audio.play` | `playSound`, `playSoundAt`, `stopSound`, `stopAll` |
| `audio.loop` | `playLoop`, `updateLoop`, `stopLoop` |
| `audio.music` | `playMusic`, `stopMusic`, `getMusicState` |
| `audio.control` | `getMasterVolume`, `setMasterVolume`, `getCategoryVolume`, `setCategoryVolume` |
| `audio.query` | `isPlaying`, `getActiveSounds`, `getSoundDuration`, `getSoundFiles`, `getSupportedFormats`, `getSampleRate` |
| `audio.register` | `registerSound`, `unregisterSound` |
| `audio.nullifyATC` | Normal tier: `setATCOverride` / `clearATCOverride` on the calling mod's own handles only |
| `audio.pleaseNitrousIWantToMurderOtherModsSounds` | Humiliation-tier (session-only consent): `getAllActiveSounds` and cross-mod `stopSound` / `stopLoop` / `isPlaying` / `updateLoop` |
| `audio.pleaseNitrousINeedToNullifyATCIBeg` | **UPPER HUMILIATION** tier (session-only consent, non-persistent, non-refcounted, resets on termination/revocation): global `setATCEnabled(false)` across all mods |

### Engine Mod Audio Permissions (`type = "engine"` required)

| Permission | Scope |
|---|---|
| `engine.audio.atc.observe` | `getATCState`, `getATCThresholds`, `getVoiceBudget`, `getVoiceAllocation`, `getMixerConfiguration` |
| `engine.audio.atc.configure` | `setATCThresholds` (enforces engine floor unless disabled by engine config) |
| `engine.audio.atc.override` | `setATCOverride`, `clearATCOverride` |
| `engine.audio.voice_budget.configure` | `setVoiceBudget` (clamped to `AudioCapabilities.maxVoices`) |
| `engine.audio.mixer.configure` | `setMixerConfiguration` |
| `engine.audio.mixer.extension` | `registerMixerExtension` (deferred to Part C+) |

## Engine Mod Contract

Engine-level audio APIs require `type: engine` in `manifest.yml` (or `type = "engine"` in `mod.manifest(...)` when unlocked). Content mods cannot invoke `engine.audio.*` APIs even if declared in `Permissions.json`.

```lua
mod.manifest({
    id = "example.audio_overhaul",
    name = "Audio Overhaul",
    type = "engine",
    capabilities = {
        "engine.audio.atc.observe",
        "engine.audio.atc.configure",
        "engine.audio.atc.override",
        "engine.audio.voice_budget.configure"
    }
})
```

Expected discipline for engine mods:
- Treat `registerMixerExtension` (deferred beyond Part A) as strictly bounded real-time DSP logic: 500-instruction per-block Uranium budget, no allocations, no file/network I/O, and no JNI calls.
- Respect hardware caps returned by `getVoiceBudget()` (`hardwareMaxVoices`).

## Audio Lua API Reference

All audio functions live on the native global `audio` table (no `tessellate.` prefix).

### Playback (`audio.play`)
- `audio.playSound(id, volume?, pitch?) -> handle` — Play a 2D one-shot sound.
- `audio.playSoundAt(id, x, y, z, volume?, pitch?) -> handle` — Play a 3D positional one-shot sound.
- `audio.stopSound(handle) -> boolean` — Stop a sound (own handles unless cross-mod permission granted).
- `audio.stopAll() -> number` — Stop all sounds owned by the calling mod.

### Looping (`audio.loop`)
- `audio.playLoop(id, x?, y?, z?, volume?, pitch?) -> handle` — Start a looping sound (2D if coordinates omitted/`nil`, 3D if provided).
- `audio.updateLoop(handle, options) -> boolean` — Update `{ x, y, z }` or `{ position = { x, y, z }, volume, pitch }`.
- `audio.stopLoop(handle) -> boolean` — Stop a looping sound.

### Music (`audio.music`)
- `audio.playMusic(id, options?) -> handle` — Play music (`options`: `{ looping, volume, crossfade }`).
- `audio.stopMusic() -> boolean` — Stop current music track.
- `audio.getMusicState() -> table` — `{ isPlaying, soundId, handle, volume, looping, crossfadeSeconds, modId }`.

### Volume (`audio.control`)
- `audio.getMasterVolume() -> number` / `audio.setMasterVolume(volume)`
- `audio.getCategoryVolume(category) -> number` / `audio.setCategoryVolume(category, volume)`
  - Supported categories: `"music"`, `"sfx"`, `"voice"`, `"ambient"`.

### Query (`audio.query` / cross-mod)
- `audio.isPlaying(handle) -> boolean`
- `audio.getActiveSounds() -> array` — Own active sounds: `{ { handle, soundId, position, volume, vOriginal, vEffective, distanceAttenuation, occlusionAttenuation, pan, reverbZone, sampleRateTier, culled, atcOverride, boost }, ... }`.
- `audio.getAllActiveSounds() -> array` — All active sounds across mods with `modId` (requires `audio.pleaseNitrousIWantToMurderOtherModsSounds`).
- `audio.getSoundDuration(id) -> number` — Duration in seconds.
- `audio.getSoundFiles() -> array` — Registered sound IDs.
- `audio.getSupportedFormats() -> array` — `{"OGG", "WAV"}`.
- `audio.getSampleRate() -> number` — Negotiated hardware sample rate.

### Registration (`audio.register`)
- `audio.registerSound(jsonString) -> boolean` — Registers a sound JSON with audio-specific fields (`id`, `file`, `category`, `looping`, `max_distance`, optional `duration`, optional `genre`, optional `importance` `0.0–10.0`, optional `sum_mixable` default `true`). Separate from `tessellate.registerContent`.
- `audio.unregisterSound(id) -> boolean` — Unregisters a sound owned by the calling mod.

### ATC & Engine Intervention
- **Safe global toggle (any mod):** `audio.setATCEnabled(true)` is always allowed.
- **Global ATC disable (Upper Humiliation):** `audio.setATCEnabled(false)` requires `audio.pleaseNitrousINeedToNullifyATCIBeg` (checked strictly at the API boundary, never inside `OboeCallback`). Non-refcounted, session-only, resets on termination/revocation.
- **Per-voice exemption:** `audio.setATCOverride(handle, "protected" | "none")` and `audio.clearATCOverride(handle)` accept either `audio.nullifyATC` (normal tier, own handles only) or `engine.audio.atc.override` (engine mod).
- **Tier 0 (`type = "engine"`):** `audio.getATCState()`, `audio.getATCThresholds()`, `audio.getVoiceBudget()`, `audio.getVoiceAllocation()`, `audio.getMixerConfiguration()`
- **Tier 1 (`type = "engine"`):** `audio.setATCThresholds(options)`, `audio.setVoiceBudget(options)`, `audio.setMixerConfiguration(options)`
- **Tier 3 (`type = "engine"`):** `audio.registerMixerExtension(extension)` (stub until later part)

## TDD-033.5 Part A — Spatial Perception Layer

### SpatialAudioSystem (`:core`)
- **Distance attenuation:** Configurable model (`inverse_square` default; `linear`, `exponential`).
- **Stereo panning:** Dot product between normalized listener-to-source vector and listener camera right vector, clamped to `[-1.0, +1.0]`, applied via equal-power stereo panning in `AudioMixer`.
- **Reverb zones:** Chunk-cached classification (`open_sky`, `indoor_room`, `enclosed_cave`) from surrounding geometry, invalidated on block/chunk/world changes.
- **Separated values (never conflated):**
  - `vOriginal` (`[0.0, 1.0]`): original playback volume requested by the caller.
  - `vEffective` (`[0.0, 1.0]`): `vOriginal * A_distance * A_occlusion` (boost is stored and applied as a separate multiplier in `AudioMixer`).
  - `sampleRateTier`: processing quality tier (used in Part C).

### OcclusionSystem (`:core`)
- Shared listener-centered 2D cache storing packed **4-bit** values (`0..15` mapped linearly to `0.0..1.0`, two cells per byte).
- Grid size is a player setting (default `16`, benchmark-adjustable per Appendix B item 5).
- Shape-aware directional occlusion: full block (`1.0`), slab (`0.5`), stairs (`0.75` with open rotated quadrant hole), and custom mod shapes.
- **Invalidation & update rules:**
  - Listener movement shifts the cache origin lazily and never performs a full-grid rebuild.
  - Sound start/move triggers incremental recompute around the source.
  - Block, chunk, and world geometry changes mark affected cells dirty for periodic tickwise recompute (`5..30` ticks, default `10`).

### AtcSystem (`:core`)
- Formula: `V_effective = V_original * A_distance * A_occlusion`.
- Hysteresis defaults: cull when `V_effective < 0.02 * V_original`, restore when `V_effective > 0.03 * V_original`.
- Culled voices remain registered in `VoiceManager` so they can be restored cleanly when audibility recovers.
- Configurable engine floor prevents lowering `cullRatio` below `engineFloorRatio` while `engineFloorEnabled` is true.
- Missing permission throws `PermissionDeniedLuaError` without killing the mod script.

## TDD-033.5 Part B — Voice Management Layer

### Voice Tiering & Pool Profiles (`VoiceTieringSystem`)
- **Tiers:**
  - `0` — Full spatial (occlusion, reverb, pan, distance)
  - `1` — Simplified spatial (cached occlusion, simplified pan, distance)
  - `2` — Reduced spatial update frequency
  - `3` — Aggressive culling
- **Selection signal:** `sound_count` (locked default) or `frame_time` (player override; slow frames drop tier regardless of sound count).
- **Profiles:** `Low` (`64`), `Medium` (`128`), `High` (`256`), `Ultra` (`512`), `Lubricious` (custom slider clamped to `AudioCapabilities.maxVoices`). Default is auto-selected from benchmark stability alongside hardware capability (advertised max alone is insufficient).

### Voice Priority, Genre Hierarchy & Allocation Order
- **Formula:** `P = V_effective × (GenreBase × Importance) × W`
- **Locked genre order & `GenreBase` multipliers (Appendix A2):**
  `1 ui (1.00) · 2 music (0.90) · 3 player (0.80) · 4 voice (0.70) · 5 monster (0.50) · 6 animal (0.45) · 7 machine (0.40) · 8 environment (0.30) · 9 ambient (0.25) · 10 other (0.20)`.
- **Player vs Voice:** player-produced sounds (hurt, coughing) use `player`; spoken dialogue uses `voice`.
- **Weighting `W` (Appendix A3):** `W = 1.0 - 0.2 × (C × Q)` clamped to `[0.8, 1.0]`, where `Q = 0` below `70%` pressure, ramps linearly `0 → 1` across `70–100%`, and clamps to `1` above `100%`. At max pressure: cheap voice (`C = 0.1`) `W = 0.98`, expensive voice (`C = 1.0`) `W = 0.80`.
- **Allocation order:** `1. Cull (ATC) → 2. Steal lowest-priority individual → 3. Degrade low-priority group members → 4. Protect UI/gameplay (priority reserve)`.
- **Priority reserve:** Ordinary low-priority voices cannot consume reserved slots set aside for UI/gameplay sounds.

### Sum-Mixed Voices (`SumMixingSystem`)
- **Three-part trigger (all required):**
  1. Same occlusion cell / spatial partition.
  2. Near each other (`distanceThresholdBlocks`, provisional default `8.0`).
  3. More than `5` simultaneous AND sane (`sum_mixable: true`, matching sound/genre, bounded group size).
- **Opt-out:** `sum_mixable: false` in sound JSON keeps sounds individual (e.g., UI clicks).
- **Dynamic centroid:** Player-configurable min/max blocks (default `0..60`). Collapses groups beyond max or at substantial stacked counts, preserving individual spatialization between min and max.

## TDD-033.5 Part C — Adaptive Processing Layer

### Adaptive Sample Rates (`AdaptiveSampleRateSystem`)
- **Tiers (driven by `V_effective`, never modifying `V_original` or `V_effective`):**
  - `100%–26%` → `48 kHz`
  - `25%–15%` → `36 kHz`
  - `14%–5%` → `24 kHz`
  - `4%–3%` → `12 kHz`
  - `< 3%` → Culled
- **Rounding (nearest tier):** upper boundaries round **down** (`25.1% → 25% → 36 kHz`); lower boundary rounds **up** (`3.5% → 4% → 12 kHz`).
- **Asymmetric hysteresis:**
  - `48/36`: down `< 25%`, up `> 27%`
  - `36/24`: down `< 15%`, up `> 17%`
  - `24/12`: down `< 5%`, up `> 6%`
  - `12/cull`: down `< 3%`, up `> 4%`
- **Safe transitions:** Committed only at safe mixer block boundaries, never mid-buffer.
- **Performance mode:** Holds the previous tier until `V_effective` crosses strictly into a known tier band.
- **Music:** Fixed at `48 kHz` and excluded from adaptive sample-rate tiers.

### Resampling & Anti-Aliasing (`AudioResampler` / `AntiAliasLowPassFilter`)
- **Single owner:** Tessellate `AudioMixer` owns all resampling directly to the device-negotiated output sample rate (no double-resampling). `OboeCallback` handles output only.
- **Quality:** 4-point Catmull-Rom **cubic** interpolation by default; **linear** interpolation fallback selected from callback-period-relative benchmarks (`p95`, `p99`).
- **Anti-aliasing:** Lightweight cascaded 2-pole low-pass filter decoupled from interpolation, applied before decimation whenever downsampling below the source clip rate (chosen over a 1-pole default for stronger attenuation above target Nyquist; see Appendix B item 14).

### Perceptual Testing Protocol (12 kHz vs 48 kHz Reference)
- Categories tested: `voice` (speech/dialogue), `animal`, `machine`, `ambient`, and high-frequency transients (`music` excluded).
- Compare `12 kHz` tier against `48 kHz` reference at equal playback loudness on both headphones and phone speakers at comfortable volume.
- Any category that loses unacceptable detail must be excluded from `12 kHz` via `setGenreExcludedFromLowestTier(genre, true)` (flooring it at `24 kHz`).

## TDD-033.5 Part D — Event & State Layer

### Event-Driven Audio State Pipeline (`AudioEventPipeline`)
- **Flow:** Game/Entity/Listener/Chunk/Block events → per-tick publication/invalidation → `AudioDispatcher` → cached spatial state → `AudioMixer` → prepared PCM blocks → `OboeCallback`.
- **Cadence:** Published every game tick with **zero dispatch on empty ticks** and **automatic coalescing/batching on lag** (no artificial delay).
- **Listener-move invalidation:** Marked dirty on listener move and recomputed **tickwise** (default `10` ticks, player-configurable `5–30` ticks with dynamic min/max bounds). Stationary sources update relative to the moving listener on the next tickwise recompute.
- **One-shot vs looping:** Tracked separately (`OneShotEntry` vs `LoopingEntry`). Long finite one-shots (`>= 1.0s` default) support tick-updates and explicit field overrides (`OneShotFieldUpdated`); looping sounds remain persistent while active.

### Nitrous Audio Benchmark Consent & Calibration (`AudioBenchmark.kt`)
- **First-launch auto-offer:** Prompted **once** after the main menu finishes loading (never auto-reprompts after proceeding or declining; persisted via `SharedPreferences`).
- **Manual recalibration:** Available from **Debug Settings** (`Audio Benchmark (Recalibrate)` / `Debug.runAudioBenchmark`), requires **fresh consent every run**, and is **strictly prohibited inside an active world** (throws `IllegalStateException`).
- **Execution:** Runs deterministically on background thread `Tessellate-AudioBenchmark` (`Thread.NORM_PRIORITY`, Appendix B item 24) while gameplay is paused. Two identical workloads/metrics always produce the exact same tuning proposal.
- **Results review:** Shows readable labels by default with per-change accept/reject checkboxes and an expandable **Show Raw Numbers** toggle displaying callback-period-relative metrics (`p95`, `p99`, CPU utilization, underruns, stable voices).
- **Declining (`[ NO THANKS ]`):** Applies locked conservative defaults: `Low` (`64` voices), `Linear` resampling, `16×16` 4-bit occlusion grid, `10`-tick spatial refresh, and performance hold enabled.

## TDD-033.5 Part E — Permissions & Extensions Layer

### Cross-Mod Permissions (Separate Lower Humiliation)
- `audio.pleaseNitrousIWantToDisfigureOtherModsSounds`: cross-mod handle control (`stopSound`, `isPlaying`, `updateLoop`, `stopLoop`). Does not grant `getAllActiveSounds()`, file access, or engine intervention.
- `audio.pleaseNitrousIWantToSeeOtherModsSounds`: grants `getAllActiveSounds()` returning `{handle, modId, soundId, position, volume}`. Does not grant handle control.
- Neither permission implies the other.

### Engine Intervention Tiers (`type = "engine"` required for `engine.audio.*`)
- **Tier 0 (observe):** `getATCState()`, `getATCThresholds()`, `getVoiceBudget()`, `getVoiceAllocation()`, `getMixerConfiguration()`.
- **Tier 1 (configure):**
  - `setATCThresholds(options)` — nullifying thresholds (`engineFloorEnabled = false` or `cullRatio <= 0`) requires `audio.pleaseNitrousINeedToNullifyATCIBeg`.
  - `setATCEnabled(enabled)` — disabling requires `audio.pleaseNitrousINeedToNullifyATCIBeg`; enabling is always allowed.
  - `setVoiceBudget(options)` — clamped to `min(AudioCapabilities.maxVoices, 512)`.
  - `setMixerConfiguration(options)` — adjusts mixer channels / soft clipping.
- **Tier 2 (override):** `setATCOverride(handle, mode)` (`"automatic"`, `"protected"`, `"force_cull"`) and `clearATCOverride(handle)`. `"protected"` requires `audio.nullifyATC`; `"force_cull"` and `"automatic"` are allowed with `engine.audio.atc.override`.
- **Tier 3 (extend):** `audio.registerMixerExtension(extension)`
  - Per-block default (`100 blocks/sec` at `48 kHz / 480 samples`), budget `500` instructions per block.
  - Per-sample mode requires `audio.pleaseNitrousINeedPerSampleLuaIBeg` (Upper Humiliation), budget `500` instructions per sample.
  - `audio.moreAudioBudget` stacking: `+1500` per separately approved grant, capped at `10,000`.
  - Zero-copy native `FloatArrayLuaUserdata` I/O (1-based Lua indexing), Appendix A4 signature `function extension:process(samples, frames, channels, sampleRate, state)` (also accepting plain 5-arg callbacks), and explicit `state` table (`state = nil` passes `nil` for stateless extensions).
  - Runs strictly inside `AudioMixer.mixNextBlock(...)` on the mixer thread — **never** inside `OboeCallback`.
  - Any instruction-budget overrun or exception disables the extension **after** the current block and logs `"Hey mod dev, you NEED to use audio.moreAudioBudget."`.

### Consent UI & Runtime Revocation
- Displays locked Appendix A6 short readable display names by default with a `"?"` button to expand the full identifier and description.
- Terminology (Appendix A9): `Lower` / `Upper` in Consent UI (internal: Lower Humiliation / Upper Humiliation), `Engine` tier for engine permissions, and `Demon King` tier for Ultra permissions.
- Distinct styling per tier: Lower (amber/orange), Upper (dark-red shimmer + exact locked Appendix A7/A8 warning text with `[ DENY ]` / `[ GRANT ]`), and Engine permissions (animated yellow/black diagonal stripes slanted left while moving right).
- Never displays `genre` or `importance` in the Consent UI.
- Runtime permission revocation is forbidden (throws `IllegalStateException`); changing permissions requires a game restart.

## Mandatory Engineering Corrections

1. **Callback frequency:** At 48 kHz with 480-sample blocks, the callback cadence is `48,000 / 480 =` **100 blocks/sec** (not 480/sec; 480/sec would mean 100-sample blocks).
2. **Mixer extension isolation:** Lua never executes inside `OboeCallback`. Prepared buffers are passed downstream across the lock-free queue.
3. **Benchmark reproducibility:** Workloads must be deterministic so identical workloads produce identical tuning proposals.
4. **Priority reserve:** UI/gameplay protection requires reserved voice allocation that ordinary low-priority voices cannot consume.
