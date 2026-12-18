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
| `audio.pleaseNitrousIWantToMurderOtherModsSounds` | Humiliation-tier (session-only consent): `getAllActiveSounds` and cross-mod `stopSound` / `stopLoop` / `isPlaying` / `updateLoop` |

### Engine Mod Audio Permissions (`type = "engine"` required)

| Permission | Scope |
|---|---|
| `engine.audio.atc.observe` | `getATCState`, `getATCThresholds`, `getVoiceBudget`, `getVoiceAllocation`, `getMixerConfiguration` |
| `engine.audio.atc.configure` | `setATCThresholds`, `setATCEnabled` (TDD-033.5 stub) |
| `engine.audio.atc.override` | `setATCOverride`, `clearATCOverride` (TDD-033.5 stub) |
| `engine.audio.voice_budget.configure` | `setVoiceBudget` (clamped to `AudioCapabilities.maxVoices`) |
| `engine.audio.mixer.configure` | `setMixerConfiguration` |
| `engine.audio.mixer.extension` | `registerMixerExtension` (TDD-033.5 stub) |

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
- Treat `registerMixerExtension` (implemented in TDD-033.5) as strictly bounded real-time DSP logic: 500-instruction per-block Uranium budget, no allocations, no file/network I/O, and no JNI calls.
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
- `audio.getActiveSounds() -> array` — Own active sounds: `{ { handle, soundId, position, volume }, ... }`.
- `audio.getAllActiveSounds() -> array` — All active sounds across mods with `modId` (requires `audio.pleaseNitrousIWantToMurderOtherModsSounds`).
- `audio.getSoundDuration(id) -> number` — Duration in seconds.
- `audio.getSoundFiles() -> array` — Registered sound IDs.
- `audio.getSupportedFormats() -> array` — `{"OGG", "WAV"}`.
- `audio.getSampleRate() -> number` — Negotiated hardware sample rate.

### Registration (`audio.register`)
- `audio.registerSound(jsonString) -> boolean` — Registers a sound JSON with audio-specific fields (`id`, `file`, `category`, `looping`, `max_distance`, optional `duration`). Separate from `tessellate.registerContent`.
- `audio.unregisterSound(id) -> boolean` — Unregisters a sound owned by the calling mod.

### Engine Intervention (`type = "engine"`)
- **Tier 0:** `audio.getATCState()` (033.5 stub), `audio.getATCThresholds()` (033.5 stub), `audio.getVoiceBudget()`, `audio.getVoiceAllocation()`, `audio.getMixerConfiguration()`
- **Tier 1:** `audio.setATCThresholds(options)` (033.5 stub), `audio.setATCEnabled(enabled)` (033.5 stub), `audio.setVoiceBudget(options)`, `audio.setMixerConfiguration(options)`
- **Tier 2:** `audio.setATCOverride(handle, mode)` (033.5 stub), `audio.clearATCOverride(handle)` (033.5 stub)
- **Tier 3:** `audio.registerMixerExtension(extension)` (033.5 stub)
