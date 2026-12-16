# Tessellate ASTC Asset Build Pipeline

## Overview
PNG files in `app/src/main/assets/textures/` remain the **editable source of truth** and are never modified or deleted by the build.
During Android resource/asset packaging, Gradle task `:app:generateAstcAssets` converts selected static/large UI and future sky/banner PNGs into standard 16-byte-header `.astc` textures under `app/build/generated/astcAssets/textures/`.

The world block/item texture atlas remains uncompressed PNG and is **not** converted to ASTC.

## Tooling & Pinned Version
- **Encoder:** ARM `astc-encoder` (`astcenc`) **v5.1.0** (`astcenc-sse4.1` on Linux x86_64)
- **Download Archive SHA-256:** `a9f61f954f8c6f75675b9b8187454a3b1328c172cb62747715a30937bb8fe7bb`
- **Cache Location:** `<root>/.gradle/astcenc/5.1.0/` (or overridden via `ASTCENC_BIN` / system `PATH`)

## Compression Profiles
| Asset | Footprint | Color Profile | Quality Flag | Rationale |
|---|---|---|---|---|
| `UI_gui_widgets.png` | `4x4` | `-cl` (LDR linear/RGB UI) | `-medium` | 9-slice widget borders & crisp pixel edges cannot tolerate coarse `6x6`/`8x8` block ringing; `4x4` keeps crispness while reducing VRAM ~4x vs RGBA8888. |
| `UI_gui_inventory.png` | `4x4` | `-cl` | `-medium` | Dense inventory grid lines and slot borders preserve clean alignment at `4x4`. |
| `UI_font_ascii.png` | `4x4` | `-cl` | `-medium` | Glyph sheet benefits from lossless-feeling `4x4` block granularity. |

Future full-bleed sky domes or soft gradient backdrops added to `astcCandidates` in `app/build.gradle.kts` may use `6x6` (`-medium`) for higher memory savings where fine 1px pixel edges are absent.

## Runtime Fallback Guarantees
1. `TexturePipeline` checks `GL_KHR_texture_compression_astc_ldr` on the active EGL/GLES context during `initGl()`.
2. Safe Mode disables ASTC loading (`allowAstcTextures = false`).
3. If the device lacks support, the `.astc` file is missing or corrupt, or `glCompressedTexImage2D` reports a GL error, `TexturePipeline` immediately deletes any incomplete GL texture handle and transparently falls back to the source PNG.
