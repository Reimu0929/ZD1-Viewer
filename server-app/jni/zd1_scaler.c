// NV12 1440x1080 -> NV12 1280x720 for the ZD1 DVR batch transcoder.
// 1440 -> 1280 is 8 destination pixels per 9 source pixels, and 1080 -> 720
// is 2 destination rows per 3 source rows. Chroma is interleaved U/V pairs and
// uses the same ratios. Returns false for any other geometry; Java scales it.

#include <jni.h>
#include <stdint.h>
#include <string.h>

#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

#if defined(__ARM_NEON)
static void scale_plane_neon_8_9(const uint8_t *src, int srcStride, int dstRows,
                                 uint8_t *dst, int dstStride) {
    static const uint8_t IDX2[8] = {9, 10, 11, 12, 13, 14, 15, 16};
    uint8x8_t idx2 = vld1_u8(IDX2);
    int groups = dstStride / 16;
    for (int y = 0; y < dstRows; y++) {
        int sy = (y * 3) >> 1;
        // 1080i: keep one field so the two fields are never woven into the
        // same output frame.
        if (dstRows == 720) sy &= ~1;
        const uint8_t *s = src + sy * srcStride;
        uint8_t *d = dst + y * dstStride;
        for (int g = 0; g < groups; g++) {
            uint8x16_t a = vld1q_u8(s + g * 18);
            uint8x16_t b = vld1q_u8(s + g * 18 + 16);
            uint8x8x3_t table;
            table.val[0] = vget_low_u8(a);
            table.val[1] = vget_high_u8(a);
            table.val[2] = vget_low_u8(b);
            uint8x8_t out1 = vget_low_u8(a);
            uint8x8_t out2 = vtbl3_u8(table, idx2);
            vst1_u8(d + g * 16, out1);
            vst1_u8(d + g * 16 + 8, out2);
        }
    }
}

// Chroma is interleaved U/V pairs. Skip one *pair* per 9 pairs
// (18 source bytes -> 16 destination bytes) so pairs stay aligned.
static void scale_chroma_neon_8_9(const uint8_t *src, int srcStride, int dstRows,
                                  uint8_t *dst, int dstStride, int swapPairs) {
    int groups = dstStride / 16;
    for (int y = 0; y < dstRows; y++) {
        int sy = (y * 3) >> 1;
        const uint8_t *s = src + sy * srcStride;
        uint8_t *d = dst + y * dstStride;
        for (int g = 0; g < groups; g++) {
            uint8x16_t v = vld1q_u8(s + g * 18);
            if (swapPairs) {
                uint8x8_t lo = vrev16_u8(vget_low_u8(v));
                uint8x8_t hi = vrev16_u8(vget_high_u8(v));
                vst1_u8(d + g * 16, lo);
                vst1_u8(d + g * 16 + 8, hi);
            } else {
                vst1q_u8(d + g * 16, v);
            }
        }
    }
}
#endif

JNIEXPORT jboolean JNICALL
Java_com_hakurei_zd1dvr_Transcoder_nativeScaleNv12Buffer(
        JNIEnv *env, jclass clazz,
        jobject srcBuffer, jint srcOffset,
        jobject dstBuffer, jint dstOffset,
        jint srcW, jint srcH, jint dstW, jint dstH, jboolean swapUv) {
    if (srcW != 1440 || srcH != 1080 || dstW != 1280 || dstH != 720) {
        return JNI_FALSE;
    }
    uint8_t *src = (uint8_t *) (*env)->GetDirectBufferAddress(env, srcBuffer);
    uint8_t *dst = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstBuffer);
    if (src == NULL || dst == NULL) {
        return JNI_FALSE;
    }
    src += srcOffset;
    dst += dstOffset;

#if defined(__ARM_NEON)
    scale_plane_neon_8_9(src, 1440, 720, dst, 1280);
    scale_chroma_neon_8_9(src + 1440 * 1080, 1440, 360, dst + 1280 * 720, 1280,
                          swapUv ? 1 : 0);
#else
    for (int y = 0; y < 720; y++) {
        int sy = ((y * 3) >> 1) & ~1;
        const uint8_t *sRow = src + sy * 1440;
        uint8_t *dRow = dst + y * 1280;
        for (int g = 0; g < 160; g++) {
            memcpy(dRow + g * 8, sRow + g * 9, 8);
        }
    }
    const uint8_t *sUv = src + 1440 * 1080;
    uint8_t *dUv = dst + 1280 * 720;
    for (int y = 0; y < 360; y++) {
        int sy = (y * 3) >> 1;
        const uint8_t *sRow = sUv + sy * 1440;
        uint8_t *dRow = dUv + y * 1280;
        if (swapUv) {
            for (int g = 0; g < 640; g++) {
                dRow[g * 2] = sRow[g * 2 + 1];
                dRow[g * 2 + 1] = sRow[g * 2];
            }
        } else {
            for (int g = 0; g < 80; g++) {
                memcpy(dRow + g * 16, sRow + g * 18, 16);
            }
        }
    }
#endif
    return JNI_TRUE;
}
