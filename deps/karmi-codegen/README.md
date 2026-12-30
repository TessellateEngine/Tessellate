# Karmi Codegen (Moshi Codegen KSP Fork)

- **Upstream Repository:** https://github.com/square/moshi
- **Original Dependency Name:** `com.squareup.moshi:moshi-kotlin-codegen`
- **Upstream License:** Apache License 2.0 (see [LICENSE](LICENSE) and [NOTICE](NOTICE) — https://www.apache.org/licenses/LICENSE-2.0)

> Forked by Tessellate — original remains Apache-2.0; changes are AGPL-3.0-only; see LICENSE (root repository `LICENSE` for Tessellate changes).

## Modifications by Tessellate

- Repackaged under `com.nitrous.tessellate.karmi.codegen.*`.
- Generates `com.nitrous.tessellate.karmi.JsonAdapter` subclasses directly via KSP `CodeGenerator` (zero runtime `kotlinpoet` or `com.squareup.*` leakage into `deps/` or `:karmi`).
- Supports `@JsonClass(generateAdapter = true)`, `@Json(name = ...)`, `@Json(ignore = ...)`, nullable fields, Kotlin default parameter values, missing-field errors, `failOnUnknown`, nested objects, and generic type parameters.
- Validates invalid targets (interfaces, enums, abstracts, missing primary constructor) with actionable KSP error diagnostics.
