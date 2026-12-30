# Karmi (Moshi + Okio Fork)

- **Upstream Repositories:**
  - Moshi: https://github.com/square/moshi
  - Okio: https://github.com/square/okio
- **Original Dependency Names:** `com.squareup.moshi:moshi`, `com.squareup.moshi:moshi-kotlin`, `com.squareup.moshi:moshi-kotlin-codegen`, `com.squareup.okio:okio`
- **Upstream License:** Apache License 2.0 (see [LICENSE](LICENSE) and [NOTICE](NOTICE) — https://www.apache.org/licenses/LICENSE-2.0)

> Forked by Tessellate — original remains Apache-2.0; changes are AGPL-3.0-only; see LICENSE (root repository `LICENSE` for Tessellate changes).

## Modifications by Tessellate

- Repackaged all runtime and codegen APIs under `com.nitrous.tessellate.karmi.*` (`com.squareup.moshi.*` and `okio.*` removed).
- Absorbed the byte/source/sink buffer layer (`KarmiBuffer`, `KarmiBufferedSource`, `KarmiBufferedSink`, `KarmiByteString`, `KarmiOptions`) directly into `:karmi` so consumers have zero external Okio dependency.
- Kept KSP code generation isolated in `:karmi-codegen` (zero KSP/codegen artifacts in `:karmi`'s runtime dependency graph).
- Added scalar optimizations:
  - Direct UTF-16 `String` reader (`KarmiStringJsonReader`) alongside direct single-encode UTF-8 byte-array reader.
  - Short-circuit `&&` check in `peekNumber()` for `fitsInLong`.
  - Allocation-free direct integer-to-buffer writes (no `Long.toString()` temporary).
  - Local position variable in `nextNonWhitespace()`.
  - Insertion-order-preserving `LinkedHashMap` semantics verified for duplicate keys, nulls, and equality.
- Added bounded `KarmiByteScanner` SIMD dispatch layer (scalar authoritative baseline + pluggable ARM64 NEON native scanner hook with fallback when SIMD is off or native is absent).
- Added Karmi DOM helpers (`KarmiJsonObject`, `KarmiJsonArray`, `KarmiJsonTokener`) to eliminate `org.json` imports across `:core` and `:app`.
