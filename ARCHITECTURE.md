# Tessellate Architecture

This document describes the architecture present in the repository's current default branch. It is an implementation map, not a frozen API contract or a roadmap. Planned work is called out separately. When this document and the source disagree, the source is authoritative.

## 1. Project shape and dependency boundaries

Tessellate is organized as eight Gradle modules:

| Module | Responsibility | Boundary |
|---|---|---|
| `:core` | World model, chunks, entities, items, registries, geometry generation, lighting, world generation, audio contracts/mixing, SIMD contracts, persistence codecs, and shared simulation logic | Kotlin/JVM; no Android or OpenGL calls |
| `:app` | Android application, engine orchestration, input, UI, OpenGL ES backend, assets, settings, persistence integration, mod management/runtime, and Android audio/native bridges | Android |
| `:luakt` | Tessellate-maintained LuaJ-derived runtime implementation and execution-budget support | Java 11 library |
| `:desktop` | JVM desktop entry point and graphics/audio backend adapters for shared-core behavior | JVM |
| `:headless` | Pure-JVM simulation runner and world-probe/CPU-mesh harness | JVM |
| `:karmi` | Shared Karmi dependency exposed through core | JVM library |
| `:karmi-codegen` | Karmi KSP code-generation module | Build-time JVM tooling |
| `:cborealis` | CBOR-related dependency used by the application | JVM library |

The application, desktop harness, and headless runner depend on `:core`. `:core` exposes `:luakt` and `:karmi` as API dependencies. `:app` additionally depends on `:luakt`, `:karmi`, and `:cborealis`; Karmi's code generator is wired through KSP. `:headless` is a pure-JVM simulation/probe executable. `:karmi-codegen` is a build-time code-generation module, while `:cborealis` supplies the CBOR-related implementation used by the application. Shared simulation code must not acquire Android or graphics dependencies merely because a client needs a feature.

The Android application uses native Android Views and widgets for platform-level UI, with a custom OpenGL renderer for in-world UI and world graphics. The desktop module remains a JVM harness/backend integration rather than a complete desktop game client. The headless module is a separate no-graphics runner.

## 2. Runtime ownership and startup

`TessellateEngine` is the Android-side orchestration point. It implements the graphics runtime and `GLSurfaceView.Renderer` contracts and coordinates:

- The graphics backend, texture pipeline, camera, and touch controller.
- The active world scene and diagnostic showcase scene.
- Application state, pause/resume, and scene mode.
- Built-in content bootstrap, settings, and the Lua/mod registry.
- In-game UI, logging, memory profiling, and platform-facing file/share intents.

The important startup dependency is content-before-world: Android registry bootstrap loads and resolves built-in definitions before the active world systems are constructed. Vanilla settings are registered before the Lua runtime is initialized. The mod registry then scans and loads eligible mods. Persisted settings are applied through the engine's settings flow.

The main scene modes are `WORLD` and `SHOWCASE`. The former hosts first-person world interaction; the latter is a diagnostic orbit scene for inspecting blocks and textures.

World-scene events are forwarded to the mod runtime for tick, block-break, player-interaction, and world-save callbacks. Mod scratchpad persistence is therefore connected to the world/engine lifecycle rather than being an unrelated UI-only feature.

## 3. World coordinates, chunks, and block data

### 3.1 World

`World` owns loaded chunks and active entities and implements the shared world-facing contracts. It supports streamed worlds configured through a `WorldSession`, as well as bounded construction paths used by tests and diagnostics.

Chunk coordinates use `Long` values. World-space block positions are translated into chunk coordinates and local coordinates using the 16-block chunk dimension. Loaded-chunk lookup and topology changes are coordinated by the world; render-side systems use topology/version information to synchronize their own state.

Initial spawn-area generation is handled so that the initial terrain is available for startup queries, while farther streaming work can be scheduled asynchronously. The world also owns entity ticking/removal, item-drop merging, lighting access, and the connection to optional save storage.

### 3.2 Chunk

A chunk contains exactly `16 × 16 × 16 = 4096` block cells. Its primary block-ID storage is a 4096-byte `ByteArray`. The local cell index is:

```kotlin
(y shl 8) or (z shl 4) or x
```

The chunk tracks derived state including emptiness, opacity, mesh dirtiness/epochs, save dirtiness/epochs, and lighting state.

Custom per-voxel metadata is stored separately in a sparse map keyed by local block index. Ordinary chunks with no custom metadata do not allocate entries for every block. Metadata values are typed (boolean, string, or integer) rather than being arbitrary live engine objects.

Block writes update the relevant dirty/save state. World-level writes also account for chunk boundaries so neighboring geometry can be invalidated when a changed block affects an edge. Raw/bulk mutation paths are intended for controlled operations such as generation and must perform the appropriate follow-up recalculation and invalidation.

### 3.3 Storage philosophy

Tessellate favors compact representations and omission of default state:

- Air-only chunks can be omitted from persistence.
- Per-voxel custom metadata is sparse.
- Uniform lighting can be represented by scalar state rather than two allocated per-voxel arrays.
- Derived render data is rebuilt from world data rather than treated as the authoritative world state.

These are implementation strategies, not guarantees that every subsystem is allocation-free.

## 4. Procedural world generation

`WorldGenRegistry` stores generation passes. Passes are ordered by ascending priority, with pass ID as a deterministic tie-breaker, and the registry is frozen during bootstrap.

The default pass pipeline includes terrain, surface shaping, caves, structure placement, ore placement, and tree features. The project's internal name for this ordered pipeline is **Atomic Lasagna**. Structure definitions are managed through the structure/Structoid pass system.

World types can select different generation paths. The default world type uses the registered pass pipeline; flat and debug worlds use dedicated paths. After generation, chunk-derived state is recalculated and the chunk is marked for the appropriate follow-up work.

## 5. Lighting

Lighting is implemented in `:core` by `LightEngine` and stored by `Chunk`. Light values use a signed range from `-16` to `+16`:

- `-16`: fully dark.
- `0`: ambient baseline.
- `+16`: maximum light.

Each chunk distinguishes **intended light**, the authoritative logical result used by gameplay-facing queries, from **rendered light**, the visual state that can catch up incrementally and trigger mesh rebuilds.

Light storage is lazy. Uniformly dark or uniformly lit chunks can retain scalar values without allocating full per-voxel buffers. Non-uniform states allocate per-voxel storage; buffers can be compacted back to uniform state when the contents permit it.

Propagation uses queued, bounded work so visual updates can be time-sliced. The implementation uses directional breadth-first traversal and primitive queue storage to limit repeated allocation and lookup overhead.

## 6. Geometry generation and rendering

### 6.1 CPU geometry

`ChunkGeometryBuilder` is a platform-independent CPU geometry builder. It reads chunk block data, neighboring chunks, and rendered light, then produces `ChunkMeshOutput`. Opaque and transparent geometry are represented separately. Compatible faces are greedily merged to reduce output geometry.

The core builder produces CPU-side vertex/index payloads. It does not create GPU objects and must remain independent of Android GL calls.

### 6.2 Parallel meshing

`ParallelChunkMesher` is a bounded worker system in `:core`. Workers generate `ChunkMeshOutput` away from the render thread and publish completed results through a concurrent queue. Work is bounded, duplicate in-flight chunk positions are tracked, and worker builders can be reused.

The worker pool exists, but parallel meshing is currently initialized as disabled by default in `WorldRenderer`. The presence of the subsystem must not be confused with it being active in every configuration.

### 6.3 GPU renderer

The Android `WorldRenderer` owns chunk GPU meshes and GL-facing work. It synchronizes with world topology, rebuilds dirty meshes, consumes completed CPU mesh outputs, uploads buffers, skips empty chunks, performs frustum culling, and orders render passes.

Opaque and cutout geometry are rendered separately from transparent geometry. Opaque/cutout work is ordered front-to-back; transparent work is ordered back-to-front. Entity rendering is a separate path from static chunk geometry.

GPU resource deletion and flushes are deferred to safe GL-thread boundaries. The renderer also owns a reusable native-buffer pool and exposes configuration for native memory pooling.

### 6.4 Graphics backend and API level

The Android backend is `GlesGraphicsBackend`, implementing the shared `GraphicsBackend` contract. The backend identifies its target as OpenGL ES 3.2 and provides buffer, vertex-array, shader, and draw operations through Android's GLES bindings. Current implementation calls use the GLES30 API surface for the operations shown in the backend; the backend's advertised version should not be interpreted as proof that every GLES 3.2 feature is used.

VAO creation/binding/deletion is part of the graphics backend contract and implementation. Do not describe planned renderer changes as completed merely because the backend exposes the underlying primitive.

## 7. Entities, items, and inventory

### 7.1 Entities

The base entity model lives in `:core`. It contains world position, velocity, bounding-box state, removal/sleeping state, and simulation counters. Physics time is expressed in seconds. Subclasses own their bounding-box update behavior.

Renderers consume platform-independent render-state snapshots rather than requiring core entities to know about GPU resources. The world coordinates entity ticking and lifecycle operations. Sleeping entities can be excluded from active simulation work when outside the active area.

### 7.2 Item drops

`ItemDropEntity` is a dynamic item entity with collision behavior, spin/bobbing presentation state, and serializable item/stack data. Nearby drops with matching item identifiers can merge. Simulation stack counts are not defined by the number of visual layers; rendering applies its own display cap.

`ItemDropMerger` uses a deliberately bounded candidate scan rather than a general-purpose spatial index. Candidate work is limited to keep worst-case processing bounded.

### 7.3 Items and inventory

The item and inventory model lives in `:core`. Items use namespaced identifiers, `ItemStack` represents an identifier and count, `Inventory` manages slots and stack insertion, and `RecipeRegistry` stores recipe definitions. Inventory operations synchronize access to slots and attempt compatible-stack insertion before consuming empty slots.

## 8. Registries and built-in content

Content uses namespaced `Identifier` values. The generic content registry supports lookup by identifier and numeric ID, tracks namespace ownership, and rejects duplicate registrations.

Built-in Android content is loaded from JSON assets during application bootstrap. Current definition families include blocks, items, recipes, and commands. Definitions are parsed and registered before the active world is created. Registries are frozen after bootstrap so normal world operation can rely on stable registrations and compact runtime IDs.

JSON definitions describe content data; they do not replace the Kotlin implementations of simulation and engine behavior.

The mod runtime also has controlled dynamic-registration paths for supported content families. Those paths have separate validation and synchronization requirements; they do not mean the built-in registries are generally mutable at arbitrary times.

## 9. Commands

The command layer contains command contracts, execution context/result types, a registry, and an in-game console. Built-in command definitions are loaded from the application's command content assets.

Commands are an application integration surface. They can interact with world/player systems through the engine, but the command console itself does not belong in the platform-independent chunk data model.

## 10. Settings and mod configuration

`SettingsManager` persists application settings as JSON in the app's files area, with fallback behavior for storage access. Parsing is tolerant per field so a malformed or missing value can fall back independently instead of invalidating the entire settings object.

`SettingsRegistry` describes setting definitions, categories, references, control types, ownership, and persistence behavior. Vanilla settings are registered through a dedicated registrar. Mod settings can store values in the mod-value map and can expose supported controls such as toggles, sliders, selectors, and actions.

The in-game mod configuration UI is backed by the same registry model. Mod configuration is not implemented by giving scripts direct access to arbitrary Android UI objects.

## 11. Mod package discovery and lifecycle

### 11.1 Package formats

`ModScanner` discovers mod folders and supported ZIP/`.tmod` archives in the application's mods directory. Folder packages use a `manifest.yml`; archives are read as streams rather than extracted wholesale. Archive scanning validates entry paths and applies entry/count limits to constrain malformed or oversized packages.

A discovered package can contain Lua scripts, manifest metadata, permission declarations, configuration data, and an optional icon. Legacy folders containing Lua files without a manifest are handled through a separate compatibility path.

### 11.2 Dependency and enablement management

`ModRegistry` coordinates discovery, dependency resolution, persisted enable/disable state, consent records, and runtime loading. Dependencies are resolved before scripts are loaded. The registry records load status and errors for the in-game Mods screen.

Enabling or disabling a mod updates persisted state and marks that a restart is required; it does not hot-unload or hot-reload the active session's script environments.

### 11.3 Consent and capabilities

Mod permissions are capability-based. The manifest declares requested capabilities; the consent store tracks user approval for the requested set. Mods requiring new consent are not loaded until that consent is resolved. Legacy folder loading explicitly avoids automatic approval.

Runtime API operations check the relevant permission before performing protected actions. The existence of an API table does not itself grant every operation within it.

## 12. LuaKT runtime and script isolation

The Android app uses the repository's `:luakt` module, a Tessellate-maintained LuaJ-derived runtime, rather than the former external LuaJ JSE dependency. The runtime creates separate Lua execution environments per script instance and loads an explicit standard-library allowlist. It does not intentionally expose arbitrary Java objects to scripts; engine APIs exchange primitive values and newly constructed Lua tables across the boundary.

The runtime includes:

- Per-script execution state and callback registration.
- An instruction meter with a default budget of 500 instructions per callback.
- Capability checks around protected engine operations.
- Per-script failure handling and optional mod-critical failure behavior.
- Persistent per-mod scratchpads with cycle, depth, entry-count, and serialized-size guards.
- Serialized dynamic-content registration with validation and bounded data/file limits.

The runtime dispatches supported lifecycle events including load, tick, block broken, and player interaction. Player-interaction callbacks can veto the interaction. World-save and graceful-shutdown paths persist mod scratchpads.

A non-permission script failure can kill the affected script instance. A script marked core/critical can cause its containing mod to be disabled on a qualifying failure. Permission denials are distinguished from ordinary runtime failures so a denied capability does not automatically count as a core-script crash.

The runtime is still an evolving API. A Kotlin method or Lua table visible in the implementation is not automatically a stable compatibility promise for third-party mods.

## 13. Persistence and save pipeline

World persistence is coordinated by `WorldSaveManager`, which implements the core world-storage contract. It serializes world metadata, chunk block data, sparse block metadata, and entities into separate files.

The current storage layout includes:

- `level.json` for world metadata.
- Base36-encoded chunk filenames under `chunks/`.
- Content-addressed master chunk blobs under `chunks/masters/` where deduplication applies.
- Separate per-chunk block-metadata data files.
- Base36-encoded entity files under `entities/`.

The save manager routes writes through a sequential I/O queue. Requests for the same chunk can be coalesced/overwritten so stale snapshots do not needlessly accumulate. It uses versioned pending snapshots, per-chunk coordination, and atomic temporary-file writes before replacement. Legacy chunk filename migration is journaled so interrupted migrations can be recovered.

Air-only chunk block data can be omitted. Chunk coordinates are encoded for filenames rather than written as ordinary decimal coordinate triplets. The exact binary encoding/compression implementation is defined by the save code and its versioned format logic; do not infer a file format solely from a filename.

Settings and mod state/consent data are stored separately from world data. Mod scratchpads are also separate from chunk/world serialization.

## 14. Threading, synchronization, and resource ownership

The broad ownership rules are:

- World generation and CPU geometry work must not issue GL calls.
- Worker-produced mesh output crosses to the renderer as CPU data; GPU upload and deletion happen at a safe GL-thread boundary.
- World/chunk state uses explicit synchronization and dirty/version signals rather than relying on render timing.
- Save snapshots must not retain mutable live buffers that can change while disk I/O is running.
- Dynamic mod content registration is serialized and validated.
- Mod callbacks execute under their script's instruction budget and failure state.
- Engine pause/shutdown coordinates world saves, scratchpad persistence, mesher shutdown, buffer-pool release, and scene release.

These are ownership constraints. They should be preserved even when implementation details change.

## 15. Memory and performance principles

Tessellate's performance work emphasizes bounded work and avoiding storage for default state:

- Compact chunk block storage and sparse custom metadata.
- Lazy/uniform lighting representation.
- Greedy geometry generation.
- Bounded asynchronous meshing with backpressure.
- Reusable native buffers where enabled.
- Frustum culling, empty-chunk skipping, and render-pass ordering.
- Coalesced asynchronous saves and atomic writes.
- Explicit script instruction budgets and bounded mod persistence.

Not every optimization is enabled by default. Parallel meshing currently defaults off, and experimental memory-management paths must be documented according to their actual runtime status rather than presented as universal production behavior. Performance claims should be tied to measured configurations and devices.

## 16. Tests and diagnostics

The repository contains shared-core JVM tests and Android local unit tests. Coverage includes registries/identifiers, entities and item drops, inventory, commands, world generation, persistence, settings/modding, rendering-related behavior, and regression cases.

The desktop target is a harness for exercising shared-core behavior without launching the Android application. Android diagnostics include logging and memory profiling facilities. Tests and diagnostic tools are part of the architecture's feedback loop, not substitutes for profiling on actual target hardware.

## 17. Architectural rules of thumb

1. Keep reusable world rules and simulation logic in `:core`.
2. Keep Android APIs, application UI, input plumbing, asset access, and GL calls in `:app`.
3. Keep the Lua runtime implementation isolated in `:luakt`; do not leak Java engine objects into script environments.
4. Do not call OpenGL from generation or meshing workers.
5. Pass CPU-side geometry results to the render thread for GPU upload.
6. Treat chunk dirty state, save epochs, and topology changes as explicit synchronization signals.
7. Register built-in content before freezing registries and creating the active world.
8. Keep intended gameplay lighting distinct from incrementally updated rendered lighting.
9. Copy/version persistence snapshots before asynchronous writes.
10. Keep mod capabilities explicit, consent records separate, and protected operations permission-checked.
11. Bound asynchronous queues, script execution, archive scanning, and persistent mod data.
12. Mark experimental and disabled-by-default systems honestly; existence in source is not proof of default activation.
13. Treat mod APIs and serialized formats as evolving until compatibility guarantees are explicitly established.

## 18. Key subsystem source mapping

Key source files implementing core architectural subsystems include:
- World & Voxel storage: `Chunk.kt`
- Meshing & Geometry generation: `ChunkMesh.kt`
- Entity lifecycle & simulation: `Entity.kt`
- Entity rendering & animation: `EntityRenderer.kt`
- Settings registry & persistence: `SettingsManager.kt`
- Audio contracts & pipeline: `AudioBackend.kt`, `AudioManager.kt`, `AudioDispatcher.kt`, `AudioMixer.kt`, `OboeAudioFramework.kt`

## 19. Audio infrastructure and modding boundaries

### Backend selection, ownership, and lifecycle

- `:core` defines `AudioBackend`, `SoundEvent`, `SoundHandle`, `AudioCapabilities`, `AudioDispatcher` (`Tessellate-Audio` single-thread coroutine executor), `AudioManager`, `AudioBufferPool`, `AudioBufferQueue`, `VoiceManager`, `AudioMixer`, and `SoundRegistry`.
- `:app` implements `OboeAudioFramework`, which owns the Android stream lifecycle, stream recreation on disconnection/route change, runtime API detection (`getAudioApi()` returning `AAudio` or `OpenSL ES` — never branching on `Build.VERSION.SDK_INT` as source of truth), and `LatencyTuner` (AAudio only; skipped on OpenSL ES, with `ErrorUnimplemented` treated as unsupported rather than failure).
- `:desktop` implements `OpenALAudioFramework` (stub throwing `NotImplementedError`); The core also contains a ServerAudioFramework command-emission adapter and NullAudioFramework test/no-op adapter; neither is a separately included Gradle module.
- `OboeAudioFramework` queries the actual opened stream sample rate and buffer frame size rather than assuming 48 kHz and feeds that negotiated configuration into `AudioMixer` to prevent double-resampling.

### Real-time callback rules

- `OboeCallback` runs on a dedicated real-time thread (`Tessellate-OboeCallback`) separate from `Tessellate-Audio`.
- It consumes primitive buffer slot indices from `AudioBufferQueue`, copies pre-mixed PCM blocks from `AudioBufferPool`, and returns slot indices without blocking.
- Real-time callback restrictions enforced: no allocations or deallocations, no file or network I/O, no blocking mutexes, no coroutine suspension, no sleeping, no logging, no expensive world queries, no unbounded loops, and no per-sample JNI calls.

### Mixer extensions and TDD-033.5 deferral

- TDD-033 provides basic linear sample summing across active voices in `AudioMixer`.
- MN spatial optimizations (ATC, voice tiering, sum-mixing, adaptive sample rate, event-driven state updates) and actual mixer extension execution are explicitly deferred to TDD-033.5 (stubs return `"not implemented"` / no-op).
- When enabled in TDD-033.5, mixer extensions execute in bounded Lua per block under a strict 500-instruction budget with zero allocations, no I/O, and no JNI.

### Handle ownership and cross-mod rules

- Every `SoundHandle` stores `ownerModId` assigned authoritatively by the engine at creation time.
- By default, `stopSound`, `isPlaying`, `updateLoop`, `stopLoop`, and `getActiveSounds` are strictly mod-scoped; passing another mod's handle throws `Permission Denied`.
- Cross-mod handle inspection and control require the humiliation-tier `audio.pleaseNitrousIWantToMurderOtherModsSounds` capability.
- Engine intervention APIs (`engine.audio.*`) require both `type = "engine"` in the mod manifest and explicit `engine.audio.*` capabilities.

## 20. Additional JVM targets and dependency modules

The Gradle build includes :headless, :karmi, :karmi-codegen, and :cborealis in addition to the application, core, desktop, and LuaKT modules.

- :headless is a JVM executable built on :core. Its HeadlessEngine creates a world without an Android activity, GL surface, or GPU renderer. It supports deterministic tick stepping, block/chunk/entity probes, item-drop merging, CPU mesh verification through ParallelChunkMesher, snapshots, and explicit shutdown.
- :karmi is a shared dependency exposed by :core; :karmi-codegen supplies its KSP code-generation integration. These are separate build modules, not packages inside the game source tree.
- :cborealis is an application dependency associated with the CBOR persistence/serialization stack. Keep its implementation boundary separate from world simulation code.

The repository's actual module graph is defined by settings.gradle.kts; module names and responsibilities should be updated there first when the build changes.

## 21. Audio subsystem: current implementation status

The audio architecture is split between platform-independent contracts and mixing in :core, and Android stream ownership in :app.

Core responsibilities include the audio backend and event models, sound registry, dispatcher, audio manager, mixer, buffer pool/queue, voice management, spatial audio, occlusion, voice tiering, adaptive sample-rate support, ATC, event pipeline, and benchmark models. These systems are distinct from the platform stream that ultimately consumes mixed PCM.

On Android, OboeAudioFramework owns Oboe stream setup and lifecycle. The native Oboe driver is conditional on a usable Android NDK/CMake toolchain at build time; when that toolchain is unavailable, the build skips the native C++ path and the runtime can fall back to Kotlin AudioTrack. The opened stream's negotiated sample rate and buffer size are used rather than assuming a fixed device configuration. Oboe's runtime-reported audio API is used for API-specific tuning decisions.

The real-time audio callback is a hard boundary. It consumes prepared PCM through bounded buffer/slot structures and must not perform blocking work, allocation, I/O, logging, coroutine suspension, unbounded loops, expensive world queries, or per-sample JNI calls. Preparation and mixing belong outside the callback.

The core contains no-op/server-oriented adapters for contexts without local playback. The desktop OpenAL adapter is currently a stub, not evidence of a complete desktop audio implementation. Audio APIs exposed to mods remain capability-checked and sound handles remain owner-scoped; engine-level cross-mod operations require their explicit engine capabilities.

## 22. SIMD capability and native-kernel boundary

SIMD support is represented by core contracts and capability records, with Android-native integration behind the app bridge. A path being declared does not mean it is compiled, supported by the current CPU, enabled, or active.

The currently enumerated paths are meshing visibility masks, direct skylight initialization, audio bulk processing, batched frustum tests, and deferred batched terrain noise. The first four have explicit per-kernel capability/availability checks; terrain noise is marked deferred. The descriptions deliberately distinguish vectorizable prepasses from scalar algorithms: greedy meshing merge, breadth-first light propagation, entity physics, and DDA raycasting are not represented as SIMD kernels.

SIMD settings are experimental and default-off. Capability queries distinguish build inclusion, device support, and deferral, and unavailable paths report a reason rather than being silently treated as active. Native loading and kernel dispatch remain platform integration responsibilities; the core contracts do not imply that every build ships native SIMD binaries.

## 23. World rendering additions: distant view and clouds

The core contains distant-view LOD and cloud-map/shape systems alongside ordinary chunk geometry. Distant-view LOD is a separate representation from full-resolution chunk meshes; its data and update policy should not be conflated with the authoritative chunk block state.

Cloud shapes are extracted into batches/blobs and now carry precomputed merged geometry. Flat cloud geometry merges compatible horizontal cells into rectangles; the fancier representation merges exposed boundary runs into quads. The renderer submits the merged CPU geometry rather than emitting a full independent prism/quad set for every source cell. Cloud frame diagnostics expose merged-quad and triangle counts alongside the unmerged-equivalent count. The cloud map remains the source of truth; generated geometry is derived data.

Chunk geometry and cloud geometry remain CPU-generated data. GPU allocation, upload, and deletion stay on the renderer/GL thread. The cloud-map texture path can allocate texture storage without uploading a redundant copy of the map texels when geometry is synthesized from the CPU-side shape batches.

## 24. Renderer memory, upload, and mesher controls

The Android renderer owns the native buffer pool and its GL-facing upload lifecycle. The pool can be reconfigured at runtime for capacity and buffer size, and exposes allocation peaks and upload-latency counters for diagnostics. Pool metrics are measurements, not proof that every upload uses the pool; fallback paths remain observable.

The parallel mesher uses a bounded ThreadPoolExecutor and bounded work queue. Its worker count can be changed at runtime within a fixed clamp, while in-flight work and completed mesh publication remain bounded. Worker resizing does not move GL work off the render thread. Parallel meshing remains a configurable renderer feature and must not be documented as universally enabled.

Chunk mesh output arrays have a recycler/pooling path to reduce repeated allocation pressure. Reuse is an ownership-sensitive optimization: arrays must not be recycled while a renderer or consumer still owns their contents. The renderer's upload and mesh replacement lifecycle is responsible for returning eligible arrays.

Texture initialization separates GL resource setup from optional atlas construction. The engine can defer atlas construction until the relevant asset-loading stage, avoiding duplicate/early atlas work. Mipmap generation and maximum texture level follow the active mipmapping setting; anisotropy capability probing is backend-aware.

Bitmap-font metadata is published as an immutable glyph map, with synchronization around metadata/bitmap loading. Font reloads requested away from the GL owner thread are staged for GL-thread consumption instead of performing GL texture operations from the wrong thread. These rules preserve the renderer's GL-thread ownership boundary.

## 25. Startup recovery and diagnostics

Startup lifecycle tracking records stages and timings, while the watchdog classifies startup failures and offers recovery actions. Safe Mode applies ephemeral runtime overrides rather than overwriting the user's normal settings. Its bypass list includes selected texture features, parallel meshing, async mesh prebuild, profiling, user UI/font overrides, and mod scripts.

Recovery work is guarded against duplicate concurrent actions. Heavy recovery/restart work can run on a worker thread, while overlay changes and other UI updates are marshalled back to the Android main thread. This is separate from engine startup and render-thread ownership: recovery must not use UI objects from a worker.

Core telemetry includes benchmark snapshots, debug diagnostics, memory telemetry, and startup lifecycle tracking. Android supplies platform-specific GC/memory sampling adapters. Diagnostic counters should be described as observability surfaces, not as performance guarantees.

## 26. Build-time native and texture asset behavior

The Android build targets API 24 minimum and conditionally configures the native Oboe/SIMD build when an Android NDK and CMake toolchain are detected. If the toolchain is unavailable, native Oboe compilation is skipped and the Kotlin audio fallback remains available. Native feature flags are generated from build-time availability; runtime CPU capability checks remain a separate gate.

ASTC assets are generated from source PNGs through an astcenc task. The task can use an explicitly configured executable or provision a pinned Linux x64 tool when permitted, verifying the downloaded archive with SHA-256. If the encoder is unavailable in offline/unsupported environments, ASTC generation is skipped and PNG assets remain the fallback. This is a build-time asset pipeline, not a guarantee that ASTC is used on every device.

---

For the project overview and build entry points, see [README.md](README.md).
