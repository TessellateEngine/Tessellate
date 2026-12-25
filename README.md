# Tessellate

[![Kotlin](https://img.shields.io/badge/Kotlin-7F52FF?style=flat&logo=kotlin&logoColor=white)](https://kotlinlang.org/)
[![Android](https://img.shields.io/badge/Android-3DDC84?style=flat&logo=android&logoColor=white)](https://developer.android.com/)
[![Linux: Planned](https://img.shields.io/badge/Linux-Planned-FFD8A8?style=flat&logo=linux&logoColor=white&logoWidth=16)](https://kernel.org/)
[![Windows: Planned](https://img.shields.io/badge/Windows-Planned-FFD8A8?style=flat&logo=data:image/svg%2bxml;base64,PHN2ZyB4bWxucz0iaHR0cDovL3d3dy53My5vcmcvMjAwMC9zdmciIHZpZXdCb3g9IjAgMCAyNCAyNCI+PHBhdGggZmlsbD0iI2ZmZiIgZD0iTTEgMWgxMHYxMEgxek0xMyAxaDEwdjEwSDEzek0xIDEzaDEwdjEwSDF6TTEzIDEzaDEwdjEwSDEzeiIvPjwvc3ZnPg==&logoWidth=16)](https://www.microsoft.com/windows)
[![Discord](https://img.shields.io/badge/Discord-Join%20the%20server-5865F2?style=flat&logo=discord&logoColor=white)](https://discord.gg/dVgxpu4NGm)
[![License: AGPL-3.0-only](https://img.shields.io/badge/License-AGPL--3.0--only-blue.svg?style=flat)](LICENSE)

**Tessellate** is an Android-first voxel sandbox built around a custom Kotlin/JVM engine and an OpenGL ES 3.2 rendering context. Its shared simulation code is kept in a platform-independent JVM module, with an ohio focus on procedural world, average voxel game building, data-driven content, and modding focused foundations.

> **We MIGHT mog Minecraft, but no promises.**
— Nitrous

## Project status

Tessellate is in **early development**. The repository contains working engine systems and an expanding gameplay foundation, but the project is not presented as a finished game or a stable release. APIs, content formats, and internal architecture may change.

The current application target is Android. The `:core` module contains shared Kotlin/JVM engine systems. The `:desktop` module is a JVM diagnostic harness for exercising shared core behavior; it is not a Windows game client or a second supported platform target.

## Current foundations

The codebase currently includes:

- **Voxel worlds:** 16 × 16 × 16 chunks, bounded test worlds, and an infinite-world streaming path.
- **Procedural generation:** ordered, priority-based world-generation passes, including terrain, caves, ores, trees, and structure placement foundations.
- **Block content:** namespaced identifiers, numeric registry IDs, block definitions, and JSON-backed content bootstrap.
- **Chunk geometry:** CPU-side greedy geometry generation with separate opaque and transparent output.
- **Lighting:** signed voxel-light values with separate intended and rendered state, plus queued, time-sliced propagation.
- **Rendering:** a custom OpenGL ES 3.2 context/backend, texture atlas pipeline, frustum culling, chunk sorting, and entity rendering.
- **Entities:** a platform-independent entity model, item drops, physics, sleeping/active ticking, and nearby item-stack merging.
- **Inventory and crafting:** stack-aware inventory operations, hotbar selection, item definitions, and recipe registry foundations.
- **Commands:** a command registry and in-game command console, with built-in command definitions loaded from content assets.
- **Persistence:** per-world metadata, compact binary chunk block data, per-chunk entity JSON, and asynchronous save operations.
- **Settings:** persistent settings, validation/default recovery, and a registry for built-in and mod-provided settings.
- **Modding foundation:** a LuaJ runtime with per-mod sandbox environments, permission records, and settings integration.

This list describes implemented foundations, not a promise that every system is feature-complete or polished for players.

## Technology

| Area | Implementation |
|---|---|
| Language | Kotlin |
| Android application | Android SDK, native Android Views/widgets, custom OpenGL ES rendering |
| Graphics context | OpenGL ES 3.2 (the current backend uses Android's GLES30 API surface for its implemented calls) |
| Application platform | Android |
| Shared engine systems | Kotlin in `:core` |
| Concurrency | Kotlin coroutines and JVM concurrency primitives |
| JSON | Moshi |
| Lua runtime | In-repository LuaJ-derived runtime in `:luakt` |
| Tests | JUnit and Robolectric |

The shared `:core` module is deliberately separated from Android and OpenGL APIs. World data, geometry generation, registries, entities, and world-generation logic live there so they can be exercised without an Android rendering context.

## Repository layout

```text
Tessellate/
├── app/       Android application, engine integration, UI, OpenGL ES rendering,
│              content assets, settings, saves, and Lua mod runtime
├── core/      Platform-independent world, entity, item, registry, math,
│              geometry, lighting, and world-generation systems
├── desktop/   JVM diagnostic harness for shared-core behavior
├── gradle/    Gradle version catalog and build configuration
├── README.md
├── ARCHITECTURE.md
└── LICENSE
```

See [ARCHITECTURE.md](ARCHITECTURE.md) for subsystem responsibilities, data flow, and important implementation boundaries.

## Building

You need JDK 17 or newer and an Android SDK installation with the platform and build tools required by the project. The wrapper uses Gradle 9.3.1; the Android build uses Android Gradle Plugin 9.1.1.

Build the Android debug APK:

```bash
./gradlew :app:assembleDebug
```

Run the shared-core unit tests:

```bash
./gradlew :core:test
```

Run the Android module's local unit tests:

```bash
./gradlew :app:testDebugUnitTest
```

Run the desktop core harness:

```bash
./gradlew :desktop:run
```

On Windows, use `gradlew.bat` instead of `./gradlew`.

These are build entry points, not a guarantee that every environment has the required Android SDK or dependency cache configured. The Android module targets API 24 as its minimum SDK and compiles against API 36.

## Platform Support

Audio backend selection is determined by runtime backend detection (`getAudioApi()`), not hardcoded `Build.VERSION.SDK_INT` checks:

| Android API | Expected backend | Status |
|---|---|---|
| 24–26 | OpenSL ES | Untested / best effort |
| 27+ | AAudio | Official target |

## Content and modding

Built-in content definitions are stored under:

- `app/src/main/assets/content/blocks/`
- `app/src/main/assets/content/items/`
- `app/src/main/assets/content/recipes/`
- `app/src/main/assets/content/commands/`

Content is loaded during application bootstrap and registered under namespaced identifiers. Registries are frozen after bootstrap so runtime world systems can rely on stable registrations.

The current Lua integration uses the in-repository LuaJ-derived runtime in `:luakt` and loads mod directories from the app's external files area. A mod directory can contain Lua source files and a `permissions.yml` or `Permissions.json` file. Lua scripts execute in isolated sandbox environments, and the runtime exposes permission-checked integration points, including mod settings and the `audio.*` modding API. The modding API is still evolving; consult the source and architecture notes before relying on a particular API surface.

## Community

Tessellate's community server is the place for project discussion and development updates.

[Join the Tessellate Discord](https://discord.gg/dVgxpu4NGm)

## License

Unless a file or component states otherwise, the original Tessellate project code authored or controlled by Nitrous is licensed under the **GNU Affero General Public License v3.0 only (AGPL-3.0-only)**. See [LICENSE](LICENSE) for the complete, unmodified license text.

Copyright (C) 2026 Nitrous, to the extent applicable to copyrightable material authored or controlled by Nitrous.

Third-party dependencies, assets, and other materials retain their own applicable licenses. See their accompanying notices and license files. The project license does not relicense material that Nitrous is not authorized to license.
