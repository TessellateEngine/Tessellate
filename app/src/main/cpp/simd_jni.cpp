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

bool hasBaselineNeon() {
#if defined(__aarch64__)
    // ASIMD/NEON is mandatory in ARMv8-A AArch64.
    return true;
#elif TESSELLATE_HAVE_NEON && defined(__linux__)
    return (getauxval(AT_HWCAP) & HWCAP_NEON) != 0;
#else
    return false;
#endif
}

inline bool isOpaqueAt(const uint8_t* blocks, const uint8_t* lut, int idx) {
    return lut[blocks[idx]] != 0;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeIsCompiledIn(
    JNIEnv*, jclass, jint /*pathOrdinal*/) {
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeDeviceSupports(
    JNIEnv*, jclass, jint /*pathOrdinal*/) {
    return hasBaselineNeon() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeBuildChunkVisibilityMask(
    JNIEnv* env, jclass,
    jobject blocksBuf, jobject lutBuf, jobject outMaskBuf, jint voxelCount) {
    const auto* blocks = static_cast<const uint8_t*>(env->GetDirectBufferAddress(blocksBuf));
    const auto* lut = static_cast<const uint8_t*>(env->GetDirectBufferAddress(lutBuf));
    auto* outMask = static_cast<uint8_t*>(env->GetDirectBufferAddress(outMaskBuf));
    if (!blocks || !lut || !outMask || voxelCount <= 0 || voxelCount > kChunkVolume) {
        return JNI_FALSE;
    }

    for (int idx = 0; idx < voxelCount; ++idx) {
        const uint8_t id = blocks[idx];
        if (id == 0) {
            outMask[idx] = 0;
            continue;
        }
        uint8_t mask = kMaskNonAir;
        if (lut[id] != 0) mask |= kMaskOpaque;

        const int lx = idx & 15;
        const int lz = (idx >> 4) & 15;
        const int ly = (idx >> 8) & 15;
        if (lx == 0 || !isOpaqueAt(blocks, lut, idx - 1)) mask |= kMaskExposedXNeg;
        if (lx == kChunkSize - 1 || !isOpaqueAt(blocks, lut, idx + 1)) mask |= kMaskExposedXPos;
        if (ly == 0 || !isOpaqueAt(blocks, lut, idx - 256)) mask |= kMaskExposedYNeg;
        if (ly == kChunkSize - 1 || !isOpaqueAt(blocks, lut, idx + 256)) mask |= kMaskExposedYPos;
        if (lz == 0 || !isOpaqueAt(blocks, lut, idx - 16)) mask |= kMaskExposedZNeg;
        if (lz == kChunkSize - 1 || !isOpaqueAt(blocks, lut, idx + 16)) mask |= kMaskExposedZPos;
        outMask[idx] = mask;
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeComputeDirectSkylightColumns(
    JNIEnv* env, jclass,
    jobject blocksBuf, jobject lutBuf, jobject outLightBuf) {
    const auto* blocks = static_cast<const uint8_t*>(env->GetDirectBufferAddress(blocksBuf));
    const auto* lut = static_cast<const uint8_t*>(env->GetDirectBufferAddress(lutBuf));
    auto* outLight = static_cast<int8_t*>(env->GetDirectBufferAddress(outLightBuf));
    if (!blocks || !lut || !outLight) {
        return JNI_FALSE;
    }

    constexpr int8_t kLit = 16;
    constexpr int8_t kDark = -16;
    for (int z = 0; z < kChunkSize; ++z) {
        const int zOff = z << 4;
        for (int x = 0; x < kChunkSize; ++x) {
            bool blocked = false;
            for (int y = kChunkSize - 1; y >= 0; --y) {
                const int idx = (y << 8) | zOff | x;
                if (!blocked && isOpaqueAt(blocks, lut, idx)) {
                    blocked = true;
                }
                outLight[idx] = blocked ? kDark : kLit;
            }
        }
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeSoftClipAudioBuffer(
    JNIEnv* env, jclass,
    jobject samplesBuf, jint sampleCount) {
    auto* samples = static_cast<float*>(env->GetDirectBufferAddress(samplesBuf));
    if (!samples || sampleCount < 0) {
        return JNI_FALSE;
    }
    int i = 0;
#if TESSELLATE_HAVE_NEON
    const float32x4_t lo = vdupq_n_f32(-1.0f);
    const float32x4_t hi = vdupq_n_f32(1.0f);
    for (; i + 4 <= sampleCount; i += 4) {
        float32x4_t v = vld1q_f32(samples + i);
        v = vminq_f32(vmaxq_f32(v, lo), hi);
        vst1q_f32(samples + i, v);
    }
#endif
    for (; i < sampleCount; ++i) {
        samples[i] = std::max(-1.0f, std::min(1.0f, samples[i]));
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_nitrous_tessellate_simd_NativeSimdBridge_nativeTestFrustumBatch(
    JNIEnv* env, jclass,
    jobject planesBuf,
    jobject minXBuf, jobject minYBuf, jobject minZBuf,
    jobject maxXBuf, jobject maxYBuf, jobject maxZBuf,
    jint count, jobject outVisibleBuf) {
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
#if TESSELLATE_HAVE_NEON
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
#endif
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
}

} // extern "C"
