# CBORealis (cbor-java Fork)

- **Upstream Repository:** https://github.com/c-rack/cbor-java
- **Original Dependency Name:** `co.nstant.in:cbor:0.9`
- **Upstream License:** Apache License 2.0 (see [LICENSE](LICENSE) and [NOTICE](NOTICE) — https://www.apache.org/licenses/LICENSE-2.0)

> Forked by Tessellate — original remains Apache-2.0; changes are AGPL-3.0-only; see LICENSE (root repository `LICENSE` for Tessellate changes).

## Modifications by Tessellate

- Repackaged under `com.nitrous.tessellate.cborealis.*` (`co.nstant.in.*` removed).
- Preserves full RFC 8949 CBOR integer domain: unsigned `0..2^64-1` and negative `-2^64..-1` (`-1 - u`), using raw 64-bit `Long` unsigned fast paths (`Long.compareUnsigned` / `divideUnsigned` / `toUnsignedString`) with lazy `BigInteger` conversion only when outside signed `Long` range.
- Deterministic canonical map encoding (RFC 8949 §4.2.1): encodes keys into scratch storage, sorts by encoded-key length then unsigned bytewise order, then emits key/value pairs in sorted order.
- Shared decoder input abstraction with two backends: buffered streaming (`BufferedStreamCborInput`) and direct `ByteArray` (`ByteArrayCborInput`), eliminating per-byte `InputStream.read()` overhead.
- Direct byte-string decoding into sized destinations with configurable preallocation limits (`maxAllocationBytes`), indefinite-length chunk support, and streaming callback decoding.
- Exact IEEE-754 binary16 half-float bit conversion verified across all 65,536 bit patterns with explicit canonical NaN policy (`0x7E00` on encode; `Float.NaN` on decode).
- Reusable UTF-8 serialization scratch buffer, configurable max nesting depth, and optional duplicate-key rejection.
