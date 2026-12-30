#include <jni.h>
#include <cstdint>
#include <cstring>
#include <algorithm>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#define TESSELLATE_HAVE_NEON 1
#else
#define TESSELLATE_HAVE_NEON 0
#endif

#if TESSELLATE_HAVE_NEON && defined(__aarch64__)
#define TESSELLATE_HAVE_AARCH64_NEON 1
#else
#define TESSELLATE_HAVE_AARCH64_NEON 0
#endif

#if TESSELLATE_HAVE_NEON && defined(__linux__)
#include <sys/auxv.h>
#include <asm/hwcap.h>
#endif

namespace {

constexpr int kChunkSize = 16;
constexpr int kChunkVolume = 4096;

constexpr uint8_t kMaskNonAir = 1u << 0;
constexpr uint8_t kMaskOpaque = 1u << 1;
constexpr uint8_t kMaskExposedXNeg = 1u << 2;
constexpr uint8_t kMaskExposedXPos = 1u << 3;
constexpr uint8_t kMaskExposedYNeg = 1u << 4;
constexpr uint8_t kMaskExposedYPos = 1u << 5;
constexpr uint8_t kMaskExposedZNeg = 1u << 6;
constexpr uint8_t kMaskExposedZPos = 1u << 7;

// CPU feature requirement bits mirrored in Kotlin SimdKernelFeatureTable (TDD-035.4 §2.3)
constexpr uint32_t kCpuFeatNone = 0u;
constexpr uint32_t kCpuFeatNeon = 1u << 0;
constexpr uint32_t kCpuFeatFp16 = 1u << 1;
constexpr uint32_t kCpuFeatDotProd = 1u << 2;

struct KernelCapabilityEntry {
    bool compiledIn;
    bool deferred;
    uint32_t requiredFeatures;
};

// Indexed strictly by SimdPath.ordinal:
//   0: MESHING_VISIBILITY_MASKS (AArch64 NEON vqtbl4q_u8 + vextq_u8)
//   1: DIRECT_SKYLIGHT_INIT     (AArch64 NEON 16-column parallel top-down scan)
//   2: AUDIO_BULK_PROCESSING    (ARM NEON cubic soft-clip)
//   3: BATCHED_FRUSTUM_TESTS    (ARM NEON SoA Gribb-Hartmann batch)
//   4: BATCHED_TERRAIN_NOISE    (deferred, not compiled in)
constexpr KernelCapabilityEntry kKernelCapabilities[] = {
    { TESSELLATE_HAVE_AARCH64_NEON != 0, false, kCpuFeatNeon },
    { TESSELLATE_HAVE_AARCH64_NEON != 0, false, kCpuFeatNeon },
    { TESSELLATE_HAVE_NEON != 0,         false, kCpuFeatNeon },
    { TESSELLATE_HAVE_NEON != 0,         false, kCpuFeatNeon },
    { false,                             true,  kCpuFeatNeon },
};

constexpr jint kKernelCount = static_cast<jint>(
    sizeof(kKernelCapabilities) / sizeof(kKernelCapabilities[0])
);

uint32_t queryDeviceCpuFeatures() {
    uint32_t flags = kCpuFeatNone;
#if defined(__aarch64__)
    // ASIMD/NEON is mandatory in ARMv8-A AArch64.
    flags |= kCpuFeatNeon;
#if defined(__linux__)
    const unsigned long hwcap = getauxval(AT_HWCAP);
#ifdef HWCAP_FPHP
    if ((hwcap & HWCAP_FPHP) != 0) flags |= kCpuFeatFp16;
#endif
#ifdef HWCAP_ASIMDDP
    if ((hwcap & HWCAP_ASIMDDP) != 0) flags |= kCpuFeatDotProd;
#endif
#endif
#elif TESSELLATE_HAVE_NEON && defined(__linux__)
    if ((getauxval(AT_HWCAP) & HWCAP_NEON) != 0) {
        flags |= kCpuFeatNeon;
    }
#endif
    return flags;
}

bool satisfiesFeatures(uint32_t deviceFeatures, uint32_t requiredFeatures) {
    return (deviceFeatures & requiredFeatures) == requiredFeatures;
}

#if TESSELLATE_HAVE_AARCH64_NEON
// Loads a 256-byte opaque LUT into 4x 64-byte NEON lookup tables normalized to 0x00 / 0xFF.
inline void loadOpaqueLut256(const uint8_t* lut, uint8x16x4_t outTables[4]) {
    const uint8x16_t zero = vdupq_n_u8(0);
    for (int t = 0; t < 4; ++t) {
        const uint8_t* base = lut + (t * 64);
        outTables[t].val[0] = vmvnq_u8(vceqq_u8(vld1q_u8(base + 0), zero));
        outTables[t].val[1] = vmvnq_u8(vceqq_u8(vld1q_u8(base + 16), zero));
        outTables[t].val[2] = vmvnq_u8(vceqq_u8(vld1q_u8(base + 32), zero));
        outTables[t].val[3] = vmvnq_u8(vceqq_u8(vld1q_u8(base + 48), zero));
    }
}

// Branchless 256-entry opacity lookup for 16 block IDs at once (returns 0xFF if opaque, 0x00 otherwise).
inline uint8x16_t lookupOpaque256(uint8x16_t ids, const uint8x16x4_t lut[4]) {
    const uint8x16_t b0 = vqtbl4q_u8(lut[0], ids);
    const uint8x16_t b1 = vqtbl4q_u8(lut[1], vsubq_u8(ids, vdupq_n_u8(64)));
    const uint8x16_t b2 = vqtbl4q_u8(lut[2], vsubq_u8(ids, vdupq_n_u8(128)));
    const uint8x16_t b3 = vqtbl4q_u8(lut[3], vsubq_u8(ids, vdupq_n_u8(192)));
    return vorrq_u8(vorrq_u8(b0, b1), vorrq_u8(b2, b3));
}
#endif

// Branchless unity-gain cubic soft-clip: u = clamp(x, -1.5, 1.5), y = clamp(u - (4/27)*u^3, -1, 1).
// Unity slope at 0, C1-smooth knee into +-1.0f, zero transcendentals, exact parity with Kotlin scalar.
constexpr float kSoftClipKnee = 1.5f;
constexpr float kSoftClipCubicCoeff = 4.0f / 27.0f;

inline float softClipCubicScalar(float s) {
#if defined(__clang__)
#pragma clang fp contract(off)
#endif
    const float u = std::max(-kSoftClipKnee, std::min(kSoftClipKnee, s));
    const float y = u - (kSoftClipCubicCoeff * u * u) * u;
    return std::max(-1.0f, std::min(1.0f, y));
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeIsCompiledIn(
    JNIEnv*, jclass, jint pathOrdinal) {
    if (pathOrdinal < 0 || pathOrdinal >= kKernelCount) {
        return JNI_FALSE;
    }
    return kKernelCapabilities[pathOrdinal].compiledIn ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeDeviceSupports(
    JNIEnv*, jclass, jint pathOrdinal) {
    if (pathOrdinal < 0 || pathOrdinal >= kKernelCount) {
        return JNI_FALSE;
    }
    const KernelCapabilityEntry& entry = kKernelCapabilities[pathOrdinal];
    if (!entry.compiledIn) {
        return JNI_FALSE;
    }
    return satisfiesFeatures(queryDeviceCpuFeatures(), entry.requiredFeatures) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeBuildChunkVisibilityMask(
    JNIEnv* env, jclass,
    jobject blocksBuf, jobject lutBuf, jobject outMaskBuf, jint voxelCount) {
#if !TESSELLATE_HAVE_AARCH64_NEON
    (void)env; (void)blocksBuf; (void)lutBuf; (void)outMaskBuf; (void)voxelCount;
    // Never run scalar C++ across JNI; fall back directly to scalar Kotlin (TDD-035.4 §3.1).
    return JNI_FALSE;
#else
    const auto* blocks = static_cast<const uint8_t*>(env->GetDirectBufferAddress(blocksBuf));
    const auto* lut = static_cast<const uint8_t*>(env->GetDirectBufferAddress(lutBuf));
    auto* outMask = static_cast<uint8_t*>(env->GetDirectBufferAddress(outMaskBuf));
    if (!blocks || !lut || !outMask || voxelCount != kChunkVolume) {
        return JNI_FALSE;
    }

    uint8x16x4_t lut4[4];
    loadOpaqueLut256(lut, lut4);

    const uint8x16_t zero = vdupq_n_u8(0);
    const uint8x16_t bitNonAir = vdupq_n_u8(kMaskNonAir);
    const uint8x16_t bitOpaque = vdupq_n_u8(kMaskOpaque);
    const uint8x16_t bitXNeg = vdupq_n_u8(kMaskExposedXNeg);
    const uint8x16_t bitXPos = vdupq_n_u8(kMaskExposedXPos);
    const uint8x16_t bitYNeg = vdupq_n_u8(kMaskExposedYNeg);
    const uint8x16_t bitYPos = vdupq_n_u8(kMaskExposedYPos);
    const uint8x16_t bitZNeg = vdupq_n_u8(kMaskExposedZNeg);
    const uint8x16_t bitZPos = vdupq_n_u8(kMaskExposedZPos);

    for (int y = 0; y < kChunkSize; ++y) {
        const int yOff = y << 8;
        for (int z = 0; z < kChunkSize; ++z) {
            const int rowIdx = yOff | (z << 4);
            const uint8x16_t ids = vld1q_u8(blocks + rowIdx);
            const uint8x16_t nonAir = vmvnq_u8(vceqq_u8(ids, zero));
            const uint8x16_t opaque = lookupOpaque256(ids, lut4);

            // X neighbors via 1-byte lane shifts with 0 at chunk edges (always exposed).
            const uint8x16_t opXNeg = vextq_u8(zero, opaque, 15);
            const uint8x16_t opXPos = vextq_u8(opaque, zero, 1);

            // Y & Z neighbor rows (chunk edges treated as non-opaque => exposed).
            const uint8x16_t opYNeg = (y > 0)
                ? lookupOpaque256(vld1q_u8(blocks + rowIdx - 256), lut4)
                : zero;
            const uint8x16_t opYPos = (y < kChunkSize - 1)
                ? lookupOpaque256(vld1q_u8(blocks + rowIdx + 256), lut4)
                : zero;
            const uint8x16_t opZNeg = (z > 0)
                ? lookupOpaque256(vld1q_u8(blocks + rowIdx - 16), lut4)
                : zero;
            const uint8x16_t opZPos = (z < kChunkSize - 1)
                ? lookupOpaque256(vld1q_u8(blocks + rowIdx + 16), lut4)
                : zero;

            uint8x16_t mask = bitNonAir;
            mask = vorrq_u8(mask, vandq_u8(opaque, bitOpaque));
            mask = vorrq_u8(mask, vbicq_u8(bitXNeg, opXNeg));
            mask = vorrq_u8(mask, vbicq_u8(bitXPos, opXPos));
            mask = vorrq_u8(mask, vbicq_u8(bitYNeg, opYNeg));
            mask = vorrq_u8(mask, vbicq_u8(bitYPos, opYPos));
            mask = vorrq_u8(mask, vbicq_u8(bitZNeg, opZNeg));
            mask = vorrq_u8(mask, vbicq_u8(bitZPos, opZPos));
            mask = vandq_u8(mask, nonAir);

            vst1q_u8(outMask + rowIdx, mask);
        }
    }
    return JNI_TRUE;
#endif
}

JNIEXPORT jboolean JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeComputeDirectSkylightColumns(
    JNIEnv* env, jclass,
    jobject blocksBuf, jobject lutBuf, jobject outLightBuf) {
#if !TESSELLATE_HAVE_AARCH64_NEON
    (void)env; (void)blocksBuf; (void)lutBuf; (void)outLightBuf;
    // Never run scalar C++ across JNI; fall back directly to scalar Kotlin (TDD-035.4 §3.1).
    return JNI_FALSE;
#else
    const auto* blocks = static_cast<const uint8_t*>(env->GetDirectBufferAddress(blocksBuf));
    const auto* lut = static_cast<const uint8_t*>(env->GetDirectBufferAddress(lutBuf));
    auto* outLight = static_cast<int8_t*>(env->GetDirectBufferAddress(outLightBuf));
    if (!blocks || !lut || !outLight) {
        return JNI_FALSE;
    }

    uint8x16x4_t lut4[4];
    loadOpaqueLut256(lut, lut4);

    const uint8x16_t litVec = vdupq_n_u8(16u);
    const uint8x16_t darkVec = vdupq_n_u8(static_cast<uint8_t>(-16));
    const uint8x16_t zero = vdupq_n_u8(0);

    // 16 X-columns in parallel per Z row, scanning top-down from y = 15 to 0.
    for (int z = 0; z < kChunkSize; ++z) {
        const int zOff = z << 4;
        uint8x16_t blocked = zero;
        for (int y = kChunkSize - 1; y >= 0; --y) {
            const int rowIdx = (y << 8) | zOff;
            const uint8x16_t ids = vld1q_u8(blocks + rowIdx);
            const uint8x16_t isOpaque = lookupOpaque256(ids, lut4);
            blocked = vorrq_u8(blocked, isOpaque);
            const uint8x16_t light = vbslq_u8(blocked, darkVec, litVec);
            vst1q_u8(reinterpret_cast<uint8_t*>(outLight + rowIdx), light);
        }
    }
    return JNI_TRUE;
#endif
}

JNIEXPORT jboolean JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeSoftClipAudioBuffer(
    JNIEnv* env, jclass,
    jobject samplesBuf, jint sampleCount) {
#if !TESSELLATE_HAVE_NEON
    (void)env; (void)samplesBuf; (void)sampleCount;
    return JNI_FALSE;
#else
    auto* samples = static_cast<float*>(env->GetDirectBufferAddress(samplesBuf));
    if (!samples || sampleCount < 0) {
        return JNI_FALSE;
    }
    int i = 0;
    const float32x4_t kneeLo = vdupq_n_f32(-kSoftClipKnee);
    const float32x4_t kneeHi = vdupq_n_f32(kSoftClipKnee);
    const float32x4_t outLo = vdupq_n_f32(-1.0f);
    const float32x4_t outHi = vdupq_n_f32(1.0f);
    const float32x4_t kCubic = vdupq_n_f32(kSoftClipCubicCoeff);

    for (; i + 4 <= sampleCount; i += 4) {
        float32x4_t u = vminq_f32(vmaxq_f32(vld1q_f32(samples + i), kneeLo), kneeHi);
        float32x4_t u2 = vmulq_f32(u, u);
        float32x4_t ku2 = vmulq_f32(kCubic, u2);
        // Separate mul + sub (not vmlsq_f32/fmls) for bit-exact IEEE-754 parity with Kotlin scalar.
        float32x4_t y = vsubq_f32(u, vmulq_f32(ku2, u));
        y = vminq_f32(vmaxq_f32(y, outLo), outHi);
        vst1q_f32(samples + i, y);
    }
    for (; i < sampleCount; ++i) {
        samples[i] = softClipCubicScalar(samples[i]);
    }
    return JNI_TRUE;
#endif
}

JNIEXPORT jboolean JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeTestFrustumBatch(
    JNIEnv* env, jclass,
    jobject planesBuf,
    jobject minXBuf, jobject minYBuf, jobject minZBuf,
    jobject maxXBuf, jobject maxYBuf, jobject maxZBuf,
    jint count, jobject outVisibleBuf) {
#if !TESSELLATE_HAVE_NEON
    (void)env; (void)planesBuf; (void)minXBuf; (void)minYBuf; (void)minZBuf;
    (void)maxXBuf; (void)maxYBuf; (void)maxZBuf; (void)count; (void)outVisibleBuf;
    return JNI_FALSE;
#else
    const auto* planes = static_cast<const float*>(env->GetDirectBufferAddress(planesBuf));
    const auto* minX = static_cast<const float*>(env->GetDirectBufferAddress(minXBuf));
    const auto* minY = static_cast<const float*>(env->GetDirectBufferAddress(minYBuf));
    const auto* minZ = static_cast<const float*>(env->GetDirectBufferAddress(minZBuf));
    const auto* maxX = static_cast<const float*>(env->GetDirectBufferAddress(maxXBuf));
    const auto* maxY = static_cast<const float*>(env->GetDirectBufferAddress(maxYBuf));
    const auto* maxZ = static_cast<const float*>(env->GetDirectBufferAddress(maxZBuf));
    auto* outVisible = static_cast<uint8_t*>(env->GetDirectBufferAddress(outVisibleBuf));
    if (!planes || !minX || !minY || !minZ || !maxX || !maxY || !maxZ || !outVisible || count < 0) {
        return JNI_FALSE;
    }

    int i = 0;
    const float32x4_t zero = vdupq_n_f32(0.0f);
    for (; i + 4 <= count; i += 4) {
        const float32x4_t loX = vld1q_f32(minX + i);
        const float32x4_t loY = vld1q_f32(minY + i);
        const float32x4_t loZ = vld1q_f32(minZ + i);
        const float32x4_t hiX = vld1q_f32(maxX + i);
        const float32x4_t hiY = vld1q_f32(maxY + i);
        const float32x4_t hiZ = vld1q_f32(maxZ + i);

        uint32x4_t vis = vdupq_n_u32(0xFFFFFFFFu);
        for (int offset = 0; offset < 24; offset += 4) {
            const float a = planes[offset];
            const float b = planes[offset + 1];
            const float c = planes[offset + 2];
            const float d = planes[offset + 3];
            const float32x4_t px = (a >= 0.0f) ? hiX : loX;
            const float32x4_t py = (b >= 0.0f) ? hiY : loY;
            const float32x4_t pz = (c >= 0.0f) ? hiZ : loZ;
            float32x4_t dist = vdupq_n_f32(d);
            dist = vmlaq_n_f32(dist, px, a);
            dist = vmlaq_n_f32(dist, py, b);
            dist = vmlaq_n_f32(dist, pz, c);
            vis = vandq_u32(vis, vcgeq_f32(dist, zero));
        }
        uint32_t lanes[4];
        vst1q_u32(lanes, vis);
        for (int k = 0; k < 4; ++k) {
            outVisible[i + k] = lanes[k] != 0 ? 1 : 0;
        }
    }
    for (; i < count; ++i) {
        uint8_t visible = 1;
        for (int offset = 0; offset < 24; offset += 4) {
            const float a = planes[offset];
            const float b = planes[offset + 1];
            const float c = planes[offset + 2];
            const float d = planes[offset + 3];
            const float px = (a >= 0.0f) ? maxX[i] : minX[i];
            const float py = (b >= 0.0f) ? maxY[i] : minY[i];
            const float pz = (c >= 0.0f) ? maxZ[i] : minZ[i];
            if (a * px + b * py + c * pz + d < 0.0f) {
                visible = 0;
                break;
            }
        }
        outVisible[i] = visible;
    }
    return JNI_TRUE;
#endif
}

#if TESSELLATE_HAVE_NEON
inline int firstMatchingLane(uint8x16_t matchMask) {
    const uint8x8_t nibbles = vshrn_n_u16(vreinterpretq_u16_u8(matchMask), 4);
    const uint64_t bits = vget_lane_u64(vreinterpret_u64_u8(nibbles), 0);
    return bits != 0 ? (__builtin_ctzll(bits) >> 2) : -1;
}
#endif

JNIEXPORT jboolean JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeKarmiScannerAvailable(
    JNIEnv*, jclass) {
#if TESSELLATE_HAVE_NEON
    return satisfiesFeatures(queryDeviceCpuFeatures(), kCpuFeatNeon) ? JNI_TRUE : JNI_FALSE;
#else
    return JNI_FALSE;
#endif
}

JNIEXPORT jint JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeKarmiSkipWhitespace(
    JNIEnv* env, jclass, jbyteArray bytesArr, jint start, jint end) {
#if !TESSELLATE_HAVE_NEON
    (void)env; (void)bytesArr; (void)start; (void)end;
    return -1;
#else
    if (!bytesArr) return -1;
    const jsize len = env->GetArrayLength(bytesArr);
    const int safeStart = std::max(0, static_cast<int>(start));
    const int safeEnd = std::min(static_cast<int>(len), static_cast<int>(end));
    if (safeStart >= safeEnd) return safeEnd;
    jbyte* raw = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(bytesArr, nullptr));
    if (!raw) return -1;
    const auto* p = reinterpret_cast<const uint8_t*>(raw);
    const uint8x16_t vSpace = vdupq_n_u8(' ');
    const uint8x16_t vNl = vdupq_n_u8('\n');
    const uint8x16_t vCr = vdupq_n_u8('\r');
    const uint8x16_t vTab = vdupq_n_u8('\t');
    int idx = safeStart;
    while (idx + 16 <= safeEnd) {
        const uint8x16_t v = vld1q_u8(p + idx);
        const uint8x16_t ws = vorrq_u8(
            vorrq_u8(vceqq_u8(v, vSpace), vceqq_u8(v, vNl)),
            vorrq_u8(vceqq_u8(v, vCr), vceqq_u8(v, vTab)));
        const int lane = firstMatchingLane(vmvnq_u8(ws));
        if (lane >= 0) {
            idx += lane;
            env->ReleasePrimitiveArrayCritical(bytesArr, raw, JNI_ABORT);
            return idx;
        }
        idx += 16;
    }
    while (idx < safeEnd) {
        const uint8_t c = p[idx];
        if (c != ' ' && c != '\n' && c != '\r' && c != '\t') break;
        ++idx;
    }
    env->ReleasePrimitiveArrayCritical(bytesArr, raw, JNI_ABORT);
    return idx;
#endif
}

JNIEXPORT jint JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeKarmiFindStringStop(
    JNIEnv* env, jclass, jbyteArray bytesArr, jint start, jint end) {
#if !TESSELLATE_HAVE_NEON
    (void)env; (void)bytesArr; (void)start; (void)end;
    return -1;
#else
    if (!bytesArr) return -1;
    const jsize len = env->GetArrayLength(bytesArr);
    const int safeStart = std::max(0, static_cast<int>(start));
    const int safeEnd = std::min(static_cast<int>(len), static_cast<int>(end));
    if (safeStart >= safeEnd) return safeEnd;
    jbyte* raw = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(bytesArr, nullptr));
    if (!raw) return -1;
    const auto* p = reinterpret_cast<const uint8_t*>(raw);
    const uint8x16_t vQuote = vdupq_n_u8('"');
    const uint8x16_t vSlash = vdupq_n_u8('\\');
    const uint8x16_t vCtrl = vdupq_n_u8(0x20);
    int idx = safeStart;
    while (idx + 16 <= safeEnd) {
        const uint8x16_t v = vld1q_u8(p + idx);
        const uint8x16_t stop = vorrq_u8(
            vorrq_u8(vceqq_u8(v, vQuote), vceqq_u8(v, vSlash)),
            vcltq_u8(v, vCtrl));
        const int lane = firstMatchingLane(stop);
        if (lane >= 0) {
            idx += lane;
            env->ReleasePrimitiveArrayCritical(bytesArr, raw, JNI_ABORT);
            return idx;
        }
        idx += 16;
    }
    while (idx < safeEnd) {
        const uint8_t c = p[idx];
        if (c == '"' || c == '\\' || c < 0x20) break;
        ++idx;
    }
    env->ReleasePrimitiveArrayCritical(bytesArr, raw, JNI_ABORT);
    return idx;
#endif
}

JNIEXPORT jint JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeKarmiFindNextStructural(
    JNIEnv* env, jclass, jbyteArray bytesArr, jint start, jint end) {
#if !TESSELLATE_HAVE_NEON
    (void)env; (void)bytesArr; (void)start; (void)end;
    return -1;
#else
    if (!bytesArr) return -1;
    const jsize len = env->GetArrayLength(bytesArr);
    const int safeStart = std::max(0, static_cast<int>(start));
    const int safeEnd = std::min(static_cast<int>(len), static_cast<int>(end));
    if (safeStart >= safeEnd) return safeEnd;
    jbyte* raw = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(bytesArr, nullptr));
    if (!raw) return -1;
    const auto* p = reinterpret_cast<const uint8_t*>(raw);
    const uint8x16_t vLBrace = vdupq_n_u8('{');
    const uint8x16_t vRBrace = vdupq_n_u8('}');
    const uint8x16_t vLBrack = vdupq_n_u8('[');
    const uint8x16_t vRBrack = vdupq_n_u8(']');
    const uint8x16_t vColon = vdupq_n_u8(':');
    const uint8x16_t vComma = vdupq_n_u8(',');
    int idx = safeStart;
    while (idx + 16 <= safeEnd) {
        const uint8x16_t v = vld1q_u8(p + idx);
        const uint8x16_t hit = vorrq_u8(
            vorrq_u8(vorrq_u8(vceqq_u8(v, vLBrace), vceqq_u8(v, vRBrace)),
                     vorrq_u8(vceqq_u8(v, vLBrack), vceqq_u8(v, vRBrack))),
            vorrq_u8(vceqq_u8(v, vColon), vceqq_u8(v, vComma)));
        const int lane = firstMatchingLane(hit);
        if (lane >= 0) {
            idx += lane;
            env->ReleasePrimitiveArrayCritical(bytesArr, raw, JNI_ABORT);
            return idx;
        }
        idx += 16;
    }
    while (idx < safeEnd) {
        const uint8_t c = p[idx];
        if (c == '{' || c == '}' || c == '[' || c == ']' || c == ':' || c == ',') break;
        ++idx;
    }
    env->ReleasePrimitiveArrayCritical(bytesArr, raw, JNI_ABORT);
    return idx;
#endif
}

JNIEXPORT jint JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeKarmiScanDigits(
    JNIEnv* env, jclass, jbyteArray bytesArr, jint start, jint end) {
#if !TESSELLATE_HAVE_NEON
    (void)env; (void)bytesArr; (void)start; (void)end;
    return -1;
#else
    if (!bytesArr) return -1;
    const jsize len = env->GetArrayLength(bytesArr);
    const int safeStart = std::max(0, static_cast<int>(start));
    const int safeEnd = std::min(static_cast<int>(len), static_cast<int>(end));
    if (safeStart >= safeEnd) return safeEnd;
    jbyte* raw = static_cast<jbyte*>(env->GetPrimitiveArrayCritical(bytesArr, nullptr));
    if (!raw) return -1;
    const auto* p = reinterpret_cast<const uint8_t*>(raw);
    const uint8x16_t vZero = vdupq_n_u8('0');
    const uint8x16_t vTen = vdupq_n_u8(10);
    int idx = safeStart;
    while (idx + 16 <= safeEnd) {
        const uint8x16_t v = vld1q_u8(p + idx);
        const uint8x16_t off = vsubq_u8(v, vZero);
        const uint8x16_t nonDigit = vcgeq_u8(off, vTen);
        const int lane = firstMatchingLane(nonDigit);
        if (lane >= 0) {
            idx += lane;
            env->ReleasePrimitiveArrayCritical(bytesArr, raw, JNI_ABORT);
            return idx;
        }
        idx += 16;
    }
    while (idx < safeEnd) {
        if (static_cast<uint8_t>(p[idx] - '0') >= 10) break;
        ++idx;
    }
    env->ReleasePrimitiveArrayCritical(bytesArr, raw, JNI_ABORT);
    return idx;
#endif
}

} // extern "C"
