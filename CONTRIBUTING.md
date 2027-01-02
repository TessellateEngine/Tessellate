# Contributing to Tessellate

Thank you for considering contributing to Tessellate.

Tessellate is an Android-first voxel sandbox built around a custom Kotlin/JVM engine. Its development prioritizes mobile performance, modular architecture, memory efficiency, and independent implementations.

This document explains how contributions work and what is expected from them.

## 1. Before contributing

Before starting substantial work:

- Check existing issues and discussions.
- Check whether the feature or fix already exists.
- Discuss major architectural changes with the maintainer.
- Avoid duplicating ongoing work.

Small fixes and straightforward improvements do not require prior approval. Large changes should be discussed before implementation to avoid wasted effort.

## 2. Development environment

The current project toolchain includes:

- Kotlin 2.2.10.
- Java 11 source/runtime compatibility.
- JDK 17 or newer for building.
- Gradle 9.3.1.
- Android Gradle Plugin 9.1.1.
- Android SDK.
- OpenGL ES 3.2 for the Android graphics context.

### Project modules

The Gradle build currently includes eight modules:

| Module | Location | Purpose |
|---|---|---|
| `:app` | `game/app` | Android application, platform integration, UI, native integration, and rendering |
| `:core` | `game/core` | Shared Kotlin/JVM engine and game logic |
| `:desktop` | `game/desktop` | JVM diagnostic harness for shared-core behavior |
| `:headless` | `game/headless` | Headless JVM entry point for running shared-core functionality without the Android client |
| `:luakt` | `deps/luakt` | Tessellate-maintained LuaJ-derived runtime used by the modding system |
| `:karmi` | `deps/karmi` | Tessellate's Moshi/Okio-derived JSON and I/O runtime |
| `:karmi-codegen` | `deps/karmi-codegen` | KSP-based adapter code generator for Karmi; kept separate from the runtime module |
| `:cborealis` | `deps/cborealis` | Tessellate-maintained CBOR implementation derived from cbor-java |

The modules under `game/` contain the game and engine entry points. The modules under `deps/` contain maintained dependency forks and supporting code-generation infrastructure.

The desktop and headless modules are JVM entry points, not replacements for the Android application. Karmi Codegen is a build-time KSP processor and is not a standalone runtime dependency.

Consult `settings.gradle.kts` for the authoritative module includes and project-directory mappings. Consult each module's Gradle build file and README for its dependencies and module-specific details.

## 3. Architecture expectations

Tessellate has its own architecture and development philosophy.

Contributions should generally:

- Keep systems modular and independently understandable.
- Avoid unnecessary allocations and dependencies.
- Consider low-memory Android devices.
- Separate platform-specific functionality from shared engine logic.
- Preserve existing storage and compatibility guarantees.
- Avoid introducing tightly coupled monolithic systems.
- Respect existing architectural decisions unless there is a justified reason to change them.

Optimization should be measurable where practical. A comment saying "faster" is not a benchmark.

## 4. Code quality

Contributions should:

- Follow existing Kotlin conventions.
- Use descriptive names.
- Avoid unexplained constants.
- Handle errors deliberately.
- Avoid unnecessary abstraction.
- Include comments when implementation details are not obvious.
- Keep code maintainable and testable.

### Explain your code

Code should have an understandable purpose.

When introducing a complicated algorithm, optimization, workaround, or architectural decision, explain:

- What problem it solves.
- Why the implementation was chosen.
- Any important limitations or trade-offs.
- Alternatives considered, when relevant.

Do not document every trivial statement. Document the reasoning that would otherwise disappear.

*If an explanation is missing, you are permitted to find Nitrous in the past and ask him about the code before he even thinks to write it.*

## 5. Testing

Contributions should include appropriate tests whenever practical.

- New behavior should have tests.
- Bug fixes should include regression tests where possible.
- Existing tests should continue passing.
- Avoid tests that merely duplicate implementation details.
- Do not silently remove or weaken tests to make a contribution pass.
- If tests cannot be run, explain why.

Performance-sensitive changes should include measurements or a clear explanation of expected improvements when practical.

Useful project test commands include:

```bash
./gradlew :core:test
./gradlew :app:testDebugUnitTest
./gradlew :headless:test
```

Run the relevant module's checks when changing code outside `:core` or `:app`. For example, Karmi, Karmi Codegen, CBORealis, LuaKT, and the JVM entry-point modules have their own Gradle tasks.

## 6. Assets and licensing

Tessellate does not accept unauthorized Mojang assets.

Any contributed textures, sounds, fonts, models, or other assets must:

- Be created by you, or used with appropriate permission.
- Have a license compatible with the project.
- Include attribution when required.
- Have their source and licensing information documented.

Do not submit assets with unclear ownership or licensing.

## 7. Submitting contributions

Contributions should explain:

- What changed.
- Why the change was necessary.
- Which systems are affected.
- Whether existing behavior changes.
- What testing was performed.

Keep changes focused. A small bug fix should not unexpectedly rewrite unrelated systems.

The maintainer may request modifications or reject contributions that conflict with the project's technical direction, quality standards, or licensing requirements.

## 8. Contribution ownership and removal

You retain copyright ownership of original work you create. Submitting a contribution does not transfer that copyright to the project maintainer.

By submitting work for inclusion, you confirm that you have the right to contribute it and agree that accepted contributions may be used, modified, and distributed as part of Tessellate under the project's **AGPL-3.0-only** license.

In practical terms:

- You retain copyright over your original contribution.
- Accepted contributions become part of the project and may be maintained or modified.
- You must not unilaterally delete accepted work from the repository or rewrite project history to remove it.
- If you want your contribution removed from the main repository, contact the maintainer and request it. The request will be discussed before a decision is made.
- The maintainer may need to retain, modify, or remove code for maintenance, security, licensing, or project reasons. Where reasonably practical, the contributor will be contacted before removal.
- Removing work from the main repository cannot erase copies already distributed, forked, or obtained under the applicable license.

The AGPL-3.0 license grants rights to recipients under its terms. A repository removal does not revoke rights already granted to those recipients.

## 9. Licensing

Tessellate is distributed under the **GNU Affero General Public License v3.0 only (AGPL-3.0-only)**, unless a file or component states otherwise.

Do not submit work that you do not have permission to license under these terms. Third-party dependencies and assets retain their own applicable licenses.

See [LICENSE](LICENSE) for the complete license text.

## 10. Contact

For private concerns, contribution questions, or matters that should not be discussed publicly, contact the project maintainer through Discord DMs (**@alert_bake**).

For technical questions and general project discussions, use GitHub Issues or Discussions where appropriate.

## 11. Final note

Tessellate is an independent project. Contributions are appreciated, but acceptance is not guaranteed.

The goal is to build a coherent, maintainable engine, not accumulate code for the sake of accumulating code.

Thanks for helping build Tessellate.
