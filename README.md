# Tessellate

[![Kotlin](https://img.shields.io/badge/Kotlin-7F52FF?style=flat&logo=kotlin&logoColor=white)](https://kotlinlang.org/)
[![Android](https://img.shields.io/badge/Android-3DDC84?style=flat&logo=android&logoColor=white)](https://developer.android.com/)
[![Linux: Planned](https://img.shields.io/badge/Linux-Planned-FFD8A8?style=flat&logo=linux&logoColor=white&logoWidth=16)](https://kernel.org/)
[![Windows: Planned](https://img.shields.io/badge/Windows-Planned-FFD8A8?style=flat&logo=data:image%2bxml;base64,PHN2ZyB4bWxucz0iaHR0cDovL3d3dy53My5vcmcvMjAwMC9zdmciIHZpZXdCb3g9IjAgMCAyNCAyNCI+PHBhdGggZmlsbD0iI2ZmZiIgZD0iTTEgMWgxMHYxMEgxek0xMyAxaDEwdjEwSDEzek0xIDEzaDEwdjEwSDF6TTEzIDEzaDEwdjEwSDEzeiIvPjwvc3ZnPg==&logoWidth=16)](https://www.microsoft.com/windows)
[![License: AGPL-3.0-only](https://img.shields.io/badge/License-AGPL--3.0--only-blue.svg?style=flat)](LICENSE)

An Android voxel sandbox game built from scratch in Kotlin.

> We MIGHT mog Minecraft, but no promises.
>
> — Nitrous

## Development Status

Tessellate is still a work in progress. Things are being built, broken, rebuilt, optimized, and occasionally questioned.

## What's in the game?

- Worlds
- Chunks
- Caves
- Trees
- Evil-ass debug items
- Horrendous textures (will be replaced in the future)
- A modding API that isn't nice to use yet because the game doesn't have enough content for mods to supplement it. Despite that, it is MOGGING Minecraft Bedrock Edition modding ALWAYS.
- Herobrine.

## Coming Eventually™

Entity AI, mobs, and models soon™.

*(Between the heat death of the omniverse and never.)*

## Modding

Tessellate has a modding API, and its documentation is available here:

[![Modding Docs](https://img.shields.io/badge/Modding-Docs-9B59B6?style=flat&logo=readthedocs&logoColor=white)](https://tessellateengine.github.io/Tessellate-Modding/)

## Building

### Requirements

- JDK 17+
- Android SDK
- Android API 24+
- A 64-bit device or environment

**Runtime warning:** Please don't run the app on a device without OpenGL ES 3.1 or newer.

You will be evaporated by the sheer anger of Nitrous.

### Build commands

Build the Android debug APK:

```bash
./gradlew :app:assembleDebug
```

Run core tests:

```bash
./gradlew :core:test
```

Run Android unit tests:

```bash
./gradlew :app:testDebugUnitTest
```

Run the desktop diagnostic harness:

```bash
./gradlew :desktop:run
```

**Note:** `:desktop` is a JVM diagnostic harness, not a desktop game client.

**Another sidenote:** Compiling without CMake and the Android NDK is allowed, but you'll lose SIMD support and Oboe. Oboe without its native build is GENUINE garbage.

## Documentation

### Repository

[![Architecture](https://img.shields.io/badge/Architecture-Overview-5965E0?style=flat&logo=github&logoColor=white)](ARCHITECTURE.md)
[![Contributing](https://img.shields.io/badge/Contributing-Guide-2DA44E?style=flat&logo=git&logoColor=white)](CONTRIBUTING.md)
[![Code of Conduct](https://img.shields.io/badge/Code_of_Conduct-Guidelines-8250DF?style=flat&logo=opensourceinitiative&logoColor=white)](CODE_OF_CONDUCT.md)
[![Security](https://img.shields.io/badge/Security-Policy-D1242F?style=flat&logo=shieldsdotio&logoColor=white)](SECURITY.md)
[![Support](https://img.shields.io/badge/Support-Guide-0969DA?style=flat&logo=github&logoColor=white)](SUPPORT.md)

### Forks and dependencies

[![CBORealis](https://img.shields.io/badge/CBORealis-CBOR-6E7781?style=flat&logo=github&logoColor=white)](deps/cborealis/README.md)
[![Karmi](https://img.shields.io/badge/Karmi-JSON%20%26%20IO-3572A5?style=flat&logo=json&logoColor=white)](deps/karmi/README.md)
[![Karmi Codegen](https://img.shields.io/badge/Karmi_Codegen-KSP-7F52FF?style=flat&logo=kotlin&logoColor=white)](deps/karmi-codegen/README.md)
[![LuaKT](https://img.shields.io/badge/LuaKT-LuaJ-000080?style=flat&logo=lua&logoColor=white)](deps/luakt/README.md)

## Community

[![Discord](https://img.shields.io/badge/Discord-Join%20the%20server-5865F2?style=flat&logo=discord&logoColor=white)](https://discord.gg/dVgxpu4NGm)

## License

Tessellate is licensed under AGPL-3.0-only. See [LICENSE](LICENSE).

Third-party dependencies retain their respective licenses.
