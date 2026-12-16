// NV12 1440x1080 -> NV12 1280x720.
//
// 1440 -> 1280 is 8 destination pixels per 9 source pixels.
// 1080 -> 720 is 2 destination rows per 3 source rows.
// The chroma plane has the same ratios (720x540 -> 640x360).
// This is intentionally a small, self-contained scaler for the benchmark.

#include <jni.h>
#include <stdint.h>
#include <string.h>

#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

#if defined(__ARM_NEON)
// 1440 -> 1280 is 8 output bytes per 9 input bytes. Process 16 output bytes
// from 18 input bytes with a two-vector table lookup.
static void scale_plane_neon_8_9(const uint8_t *src, int srcStride, int dstRows,
                                 uint8_t *dst, int dstStride) {
    static const uint8_t IDX2[8] = {9, 10, 11, 12, 13, 14, 15, 16};
    uint8x8_t idx2 = vld1_u8(IDX2);
    int groups = dstStride / 16;
    for (int y = 0; y < dstRows; y++) {
        int sy = (y * 3) >> 1;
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
#endif

JNIEXPORT jboolean JNICALL
Java_com_hakurei_zd1bench_BenchRunner_nativeScaleNv12Buffer(
        JNIEnv *env, jclass clazz,
        jobject srcBuffer, jint srcOffset,
        jobject dstBuffer, jint dstOffset,
        jint srcW, jint srcH, jint dstW, jint dstH) {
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
    // Luma and chroma both use the same byte-level 8/9 pattern.
    scale_plane_neon_8_9(src, 1440, 720, dst, 1280);
    scale_plane_neon_8_9(src + 1440 * 1080, 1440, 360, dst + 1280 * 720, 1280);
#else
    // Luma: 720 destination rows, 1280 pixels per row.
    for (int y = 0; y < 720; y++) {
        int sy = (y * 3) >> 1;
        const uint8_t *sRow = src + sy * 1440;
        uint8_t *dRow = dst + y * 1280;
        for (int g = 0; g < 160; g++) {
            memcpy(dRow + g * 8, sRow + g * 9, 8);
        }
    }

    // Chroma: interleaved U/V pairs. 360 destination rows, 640 pairs per row.
    const uint8_t *sUv = src + 1440 * 1080;
    uint8_t *dUv = dst + 1280 * 720;
    for (int y = 0; y < 360; y++) {
        int sy = (y * 3) >> 1;
        const uint8_t *sRow = sUv + sy * 1440;
        uint8_t *dRow = dUv + y * 1280;
        for (int g = 0; g < 80; g++) {
            memcpy(dRow + g * 16, sRow + g * 18, 16);
        }
    }
#endif
    return JNI_TRUE;
}

// RGBA8888 (from glReadPixels) -> NV12. glReadPixels returns the framebuffer
// bottom-up, so flipY reverses the source row order while writing.
//
// The source is RGBA (not BGRA): Android's GLES20.glReadPixels returns RGBA.
static inline uint8_t clamp_u8(int v) {
    if (v < 0) return 0;
    if (v > 255) return 255;
    return (uint8_t) v;
}

static void rgba_to_nv12_c(const uint8_t *src, int stride, uint8_t *dst,
                           int width, int height, int flipY) {
    for (int y = 0; y < height; y++) {
        int sy = flipY ? (height - 1 - y) : y;
        const uint8_t *s = src + sy * stride;
        uint8_t *d = dst + y * width;
        for (int x = 0; x < width; x++) {
            int r = s[x * 4];
            int g = s[x * 4 + 1];
            int b = s[x * 4 + 2];
            d[x] = clamp_u8(((47 * r + 157 * g + 16 * b + 128) >> 8) + 16);
        }
    }
    uint8_t *uv = dst + width * height;
    for (int y = 0; y < height / 2; y++) {
        int sy = flipY ? (height - 2 - 2 * y) : (2 * y);
        const uint8_t *s = src + sy * stride;
        uint8_t *d = uv + y * width;
        for (int x = 0; x < width / 2; x++) {
            int r = s[x * 8];
            int g = s[x * 8 + 1];
            int b = s[x * 8 + 2];
            int u = ((-26 * r - 86 * g + 112 * b + 128) >> 8) + 128;
            int v = ((112 * r - 102 * g - 10 * b + 128) >> 8) + 128;
            d[x * 2] = clamp_u8(u);
            d[x * 2 + 1] = clamp_u8(v);
        }
    }
}

#if defined(__ARM_NEON)
static void rgba_to_nv12_neon(const uint8_t *src, int stride, uint8_t *dst,
                              int width, int height, int flipY) {
    uint8_t *uv = dst + width * height;

    for (int y = 0; y < height; y++) {
        int sy = flipY ? (height - 1 - y) : y;
        const uint8_t *s = src + sy * stride;
        uint8_t *d = dst + y * width;
        int x = 0;
        for (; x + 8 <= width; x += 8) {
            uint8x8x4_t p = vld4_u8(s + x * 4);
            uint16x8_t r = vmovl_u8(p.val[0]);
            uint16x8_t g = vmovl_u8(p.val[1]);
            uint16x8_t b = vmovl_u8(p.val[2]);
            uint16x8_t yy = vmulq_n_u16(r, 47);
            yy = vmlaq_n_u16(yy, g, 157);
            yy = vmlaq_n_u16(yy, b, 16);
            yy = vaddq_u16(yy, vdupq_n_u16(128));
            yy = vshrq_n_u16(yy, 8);
            yy = vaddq_u16(yy, vdupq_n_u16(16));
            vst1_u8(d + x, vmovn_u16(yy));
        }
        for (; x < width; x++) {
            int r = s[x * 4];
            int g = s[x * 4 + 1];
            int b = s[x * 4 + 2];
            d[x] = clamp_u8(((47 * r + 157 * g + 16 * b + 128) >> 8) + 16);
        }
    }

    const int halfW = width / 2;
    for (int y = 0; y < height / 2; y++) {
        int sy = flipY ? (height - 2 - 2 * y) : (2 * y);
        const uint8_t *s = src + sy * stride;
        uint8_t *d = uv + y * width;
        int x = 0;
        // 8 chroma samples from 16 source pixels (nearest, even pixels).
        for (; x + 8 <= halfW; x += 8) {
            uint8x16x4_t p = vld4q_u8(s + x * 8);
            uint8x8x2_t re = vuzp_u8(vget_low_u8(p.val[0]), vget_high_u8(p.val[0]));
            uint8x8x2_t ge = vuzp_u8(vget_low_u8(p.val[1]), vget_high_u8(p.val[1]));
            uint8x8x2_t be = vuzp_u8(vget_low_u8(p.val[2]), vget_high_u8(p.val[2]));
            int16x8_t r = vreinterpretq_s16_u16(vmovl_u8(re.val[0]));
            int16x8_t g = vreinterpretq_s16_u16(vmovl_u8(ge.val[0]));
            int16x8_t b = vreinterpretq_s16_u16(vmovl_u8(be.val[0]));
            int16x8_t u = vmulq_n_s16(r, -26);
            u = vmlaq_n_s16(u, g, -86);
            u = vmlaq_n_s16(u, b, 112);
            u = vaddq_s16(u, vdupq_n_s16(128));
            u = vshrq_n_s16(u, 8);
            u = vaddq_s16(u, vdupq_n_s16(128));
            int16x8_t v = vmulq_n_s16(r, 112);
            v = vmlaq_n_s16(v, g, -102);
            v = vmlaq_n_s16(v, b, -10);
            v = vaddq_s16(v, vdupq_n_s16(128));
            v = vshrq_n_s16(v, 8);
            v = vaddq_s16(v, vdupq_n_s16(128));
            uint8x8x2_t out;
            out.val[0] = vreinterpret_u8_s8(vmovn_s16(u));
            out.val[1] = vreinterpret_u8_s8(vmovn_s16(v));
            vst2_u8(d + x * 2, out);
        }
        for (; x < halfW; x++) {
            int r = s[x * 8];
            int g = s[x * 8 + 1];
            int b = s[x * 8 + 2];
            int u = ((-26 * r - 86 * g + 112 * b + 128) >> 8) + 128;
            int v = ((112 * r - 102 * g - 10 * b + 128) >> 8) + 128;
            d[x * 2] = clamp_u8(u);
            d[x * 2 + 1] = clamp_u8(v);
        }
    }
}
#endif

JNIEXPORT jboolean JNICALL
Java_com_hakurei_zd1bench_BenchRunner_nativeRgbaToNv12(
        JNIEnv *env, jclass clazz,
        jobject rgbaBuffer, jobject nv12Buffer,
        jint width, jint height, jboolean flipY) {
    if (width <= 0 || height <= 0 || (width & 1) || (height & 1)) {
        return JNI_FALSE;
    }
    uint8_t *src = (uint8_t *) (*env)->GetDirectBufferAddress(env, rgbaBuffer);
    uint8_t *dst = (uint8_t *) (*env)->GetDirectBufferAddress(env, nv12Buffer);
    if (src == NULL || dst == NULL) {
        return JNI_FALSE;
    }
#if defined(__ARM_NEON)
    rgba_to_nv12_neon(src, width * 4, dst, width, height, flipY ? 1 : 0);
#else
    rgba_to_nv12_c(src, width * 4, dst, width, height, flipY ? 1 : 0);
#endif
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_hakurei_zd1bench_BenchRunner_nativeRgbaToNv12Strided(
        JNIEnv *env, jclass clazz,
        jobject rgbaBuffer, jint rgbaOffset, jobject nv12Buffer,
        jint width, jint height, jint stride, jboolean flipY) {
    if (width <= 0 || height <= 0 || (width & 1) || (height & 1)
            || stride < width * 4) {
        return JNI_FALSE;
    }
    uint8_t *src = (uint8_t *) (*env)->GetDirectBufferAddress(env, rgbaBuffer);
    uint8_t *dst = (uint8_t *) (*env)->GetDirectBufferAddress(env, nv12Buffer);
    if (src == NULL || dst == NULL) {
        return JNI_FALSE;
    }
    src += rgbaOffset;
#if defined(__ARM_NEON)
    rgba_to_nv12_neon(src, stride, dst, width, height, flipY ? 1 : 0);
#else
    rgba_to_nv12_c(src, stride, dst, width, height, flipY ? 1 : 0);
#endif
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_hakurei_zd1bench_BenchRunner_nativeScaleNv12(
        JNIEnv *env, jclass clazz,
        jbyteArray srcArray, jbyteArray dstArray,
        jint srcW, jint srcH, jint dstW, jint dstH) {
    if (srcW != 1440 || srcH != 1080 || dstW != 1280 || dstH != 720) {
        return JNI_FALSE;
    }

    jbyte *src = (*env)->GetByteArrayElements(env, srcArray, NULL);
    jbyte *dst = (*env)->GetByteArrayElements(env, dstArray, NULL);
    if (src == NULL || dst == NULL) {
        if (src != NULL) (*env)->ReleaseByteArrayElements(env, srcArray, src, JNI_ABORT);
        if (dst != NULL) (*env)->ReleaseByteArrayElements(env, dstArray, dst, JNI_ABORT);
        return JNI_FALSE;
    }

    const uint8_t *s = (const uint8_t *) src;
    uint8_t *d = (uint8_t *) dst;

    // Luma: 720 destination rows, 1280 pixels per row.
    for (int y = 0; y < 720; y++) {
        int sy = (y * 3) >> 1;
        const uint8_t *sRow = s + sy * 1440;
        uint8_t *dRow = d + y * 1280;
        for (int g = 0; g < 160; g++) {
            memcpy(dRow + g * 8, sRow + g * 9, 8);
        }
    }

    // Chroma: interleaved U/V pairs. 360 destination rows, 640 pairs per row.
    const uint8_t *sUv = s + 1440 * 1080;
    uint8_t *dUv = d + 1280 * 720;
    for (int y = 0; y < 360; y++) {
        int sy = (y * 3) >> 1;
        const uint8_t *sRow = sUv + sy * 1440;
        uint8_t *dRow = dUv + y * 1280;
        for (int g = 0; g < 80; g++) {
            memcpy(dRow + g * 16, sRow + g * 18, 16);
        }
    }

    (*env)->ReleaseByteArrayElements(env, srcArray, src, JNI_ABORT);
    (*env)->ReleaseByteArrayElements(env, dstArray, dst, 0);
    return JNI_TRUE;
}
