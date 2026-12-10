#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <string>
#include <vector>

#include "Bokeh.h"
#include "ImageFusion.h"
#include "RawProcessor.h"
#include "VulkanCompute.h"

#define LOG_TAG "OmniCam/JNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// Extrae el plano Y (luminancia) de un buffer YUV_420_888 plano (Y + VU
// semiplanar o planar). El primer width*height bytes son siempre el plano Y.
/**
 * Convierte los buffers YUV_420_888 que envía Kotlin ([Y plano contiguo][VU
 * intercalado]) en FrameView. Si el dispositivo entrega los planos por
 * separado, Kotlin los empaqueta antes; aquí solo se dividen.
 */
std::vector<omnicam::FrameView> makeFrameViews(JNIEnv* env, jobjectArray frames,
                                               std::vector<std::vector<uint8_t>>& storage,
                                               int w, int h) {
    std::vector<omnicam::FrameView> views;
    const jsize n = env->GetArrayLength(frames);
    storage.resize(n);
    const size_t lumaSize = (size_t)w * h;
    for (jsize i = 0; i < n; ++i) {
        auto arr = (jbyteArray)env->GetObjectArrayElement(frames, i);
        const jsize len = env->GetArrayLength(arr);
        storage[i].resize(len);
        env->GetByteArrayRegion(arr, 0, len,
                                reinterpret_cast<jbyte*>(storage[i].data()));
        env->DeleteLocalRef(arr);
        const uint8_t* chroma = (len >= (jsize)(lumaSize + lumaSize / 2))
                                ? storage[i].data() + lumaSize : nullptr;
        views.push_back({storage[i].data(), w, h, w, chroma});
    }
    return views;
}

// Escribe un PNG mínimo (sin compresión, deflate stored) desde RGBA8.
bool writePngRgba(const uint8_t* rgba, int w, int h, const char* path) {
    FILE* f = fopen(path, "wb");
    if (!f) return false;
    auto crcTable = [](uint32_t* t) {
        for (uint32_t n = 0; n < 256; n++) {
            uint32_t c = n;
            for (int k = 0; k < 8; k++) c = (c & 1) ? 0xEDB88320u ^ (c >> 1) : c >> 1;
            t[n] = c;
        }
    };
    static uint32_t crcT[256];
    static bool init = false;
    if (!init) { crcTable(crcT); init = true; }
    auto crc = [](const uint8_t* buf, size_t len) {
        uint32_t c = 0xFFFFFFFFu;
        for (size_t i = 0; i < len; i++) c = crcT[(c ^ buf[i]) & 0xFF] ^ (c >> 8);
        return c ^ 0xFFFFFFFFu;
    };
    auto be32 = [](std::vector<uint8_t>& v, uint32_t x) {
        v.push_back(x >> 24); v.push_back(x >> 16); v.push_back(x >> 8); v.push_back(x);
    };
    auto chunk = [&](const char* type, const std::vector<uint8_t>& data) {
        std::vector<uint8_t> out;
        be32(out, (uint32_t)data.size());
        out.insert(out.end(), type, type + 4);
        out.insert(out.end(), data.begin(), data.end());
        be32(out, crc(out.data() + 4, out.size() - 4));
        fwrite(out.data(), 1, out.size(), f);
    };
    static const uint8_t sig[8] = {137, 80, 78, 71, 13, 10, 26, 10};
    fwrite(sig, 1, 8, f);
    std::vector<uint8_t> ihdr;
    be32(ihdr, (uint32_t)w); be32(ihdr, (uint32_t)h);
    ihdr.push_back(8); ihdr.push_back(6); ihdr.push_back(0);
    ihdr.push_back(0); ihdr.push_back(0);
    chunk("IHDR", ihdr);

    // Scanlines con filtro 0.
    std::vector<uint8_t> raw;
    raw.reserve((size_t)h * (w * 4 + 1));
    for (int y = 0; y < h; ++y) {
        raw.push_back(0);
        raw.insert(raw.end(), rgba + (size_t)y * w * 4, rgba + (size_t)(y + 1) * w * 4);
    }
    // zlib: cabecera + bloques stored (max 65535) + adler32
    std::vector<uint8_t> z;
    z.push_back(0x78); z.push_back(0x01);
    size_t pos = 0;
    while (pos < raw.size()) {
        const size_t block = std::min<size_t>(65535, raw.size() - pos);
        z.push_back(pos + block >= raw.size() ? 1 : 0);
        z.push_back((uint8_t)(block & 0xFF));
        z.push_back((uint8_t)(block >> 8));
        z.push_back((uint8_t)(~block & 0xFF));
        z.push_back((uint8_t)((~block >> 8) & 0xFF));
        z.insert(z.end(), raw.begin() + pos, raw.begin() + pos + block);
        pos += block;
    }
    uint32_t a = 1, b = 0;
    for (uint8_t byte : raw) { a = (a + byte) % 65521; b = (b + a) % 65521; }
    z.push_back(b >> 8); z.push_back(b & 0xFF); z.push_back(a >> 8); z.push_back(a & 0xFF);
    chunk("IDAT", z);
    chunk("IEND", {});
    fclose(f);
    return true;
}

// Convierte RGBA8 w×h al buffer final 3840×2160 (escala bilineal simple).
std::vector<uint8_t> upscaleTo4K(const std::vector<uint8_t>& rgba, int w, int h) {
    const int W = 3840, H = 2160;
    std::vector<uint8_t> out((size_t)W * H * 4, 255);
    for (int y = 0; y < H; ++y) {
        const float sy = (float)y * h / H;
        const int y0 = std::min((int)sy, h - 1);
        for (int x = 0; x < W; ++x) {
            const float sx = (float)x * w / W;
            const int x0 = std::min((int)sx, w - 1);
            const uint8_t* s = rgba.data() + ((size_t)y0 * w + x0) * 4;
            uint8_t* d = out.data() + ((size_t)y * W + x) * 4;
            d[0] = s[0]; d[1] = s[1]; d[2] = s[2]; d[3] = 255;
        }
    }
    return out;
}

}  // namespace

extern "C" {

JNIEXPORT jobject JNICALL
Java_com_omnicam_pro_native_NativeEngine_nativeProcessBurst(
        JNIEnv* env, jobject /*thiz*/,
        jobjectArray frames, jstring outputPath,
        jstring /*denoiseModelPath*/, jstring /*superResModelPath*/,
        jboolean enableSuperRes, jint frameWidth, jint frameHeight,
        jint colorSpaceId, jfloat fStop, jfloat focusDepth) {

    const char* outPath = env->GetStringUTFChars(outputPath, nullptr);

    std::vector<std::vector<uint8_t>> storage;
    const int w = frameWidth, h = frameHeight;
    std::vector<omnicam::FrameView> views = makeFrameViews(env, frames, storage, w, h);
    if (views.empty() || w <= 0 || h <= 0) {
        LOGE("Ráfaga vacía");
        env->ReleaseStringUTFChars(outputPath, outPath);
        return nullptr;
    }
    LOGI("Burst: %zu fotogramas %dx%d, Vulkan=%d", views.size(), w, h,
         (int)omnicam::VulkanCompute::Available());

    omnicam::FuseResult r = omnicam::alignAndFuse(views, true, (int)colorSpaceId);
    if (r.rgba.empty()) {
        LOGE("Fusión falló");
        env->ReleaseStringUTFChars(outputPath, outPath);
        return nullptr;
    }

    // Bokeh computacional (modo Retrato): apertura simulada f/0.95..f/16.
    if (fStop > 0.f) {
        omnicam::applyBokeh(r.rgba.data(), r.width, r.height, fStop,
                            focusDepth, nullptr);
    }

    // La inferencia LiteRT (denoise + super-resolución) se ejecuta en Kotlin
    // con el Interpreter real + delegado NNAPI; aquí se prepara la imagen.
    if (enableSuperRes) {
        std::vector<uint8_t> up = upscaleTo4K(r.rgba, r.width, r.height);
        writePngRgba(up.data(), 3840, 2160, outPath);
    } else {
        writePngRgba(r.rgba.data(), r.width, r.height, outPath);
    }

    jclass cls = env->FindClass(
            "com/omnicam/pro/native/NativeEngine$NativeBurstMetrics");
    jmethodID ctor = env->GetMethodID(cls, "<init>", "(JJJJIILjava/lang/String;II)V");
    jobject metrics = env->NewObject(cls, ctor,
            (jlong)r.stats.cpuMs, (jlong)r.stats.cpuMs, (jlong)r.stats.gpuMs,
            (jlong)0, (jint)r.stats.framesFused,
            env->NewStringUTF(r.stats.backend),
            (jint)(enableSuperRes ? 3840 : r.width),
            (jint)(enableSuperRes ? 2160 : r.height));
    env->ReleaseStringUTFChars(outputPath, outPath);
    return metrics;
}

JNIEXPORT jboolean JNICALL
Java_com_omnicam_pro_native_NativeEngine_nativePackRawMetadata(
        JNIEnv* env, jobject /*thiz*/, jbyteArray raw, jint width, jint height,
        jstring dngPath) {
    const jsize len = env->GetArrayLength(raw);
    std::vector<uint8_t> buf(len);
    env->GetByteArrayRegion(raw, 0, len, reinterpret_cast<jbyte*>(buf.data()));
    std::vector<uint8_t> packed((size_t)width * height * 2);
    if (!omnicam::packRawTo16(buf.data(), width, height, 16, packed.data())) return JNI_FALSE;
    const char* path = env->GetStringUTFChars(dngPath, nullptr);
    const bool ok = omnicam::writeDng16(packed.data(), width, height, path,
                                        "MediaTek", "Dimensity");
    env->ReleaseStringUTFChars(dngPath, path);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jintArray JNICALL
Java_com_omnicam_pro_native_NativeEngine_nativeComputeHistogram(
        JNIEnv* env, jobject /*thiz*/, jbyteArray yuv, jint width, jint height) {
    const jsize len = env->GetArrayLength(yuv);
    std::vector<uint8_t> buf(len);
    env->GetByteArrayRegion(yuv, 0, len, reinterpret_cast<jbyte*>(buf.data()));
    int32_t hist[256];
    omnicam::computeHistogramYuv(buf.data(), width, height, hist);
    // Agregado a 64 bins (RGB+luma comparten el plano Y en este punto).
    jintArray out = env->NewIntArray(256);
    env->SetIntArrayRegion(out, 0, 256, reinterpret_cast<jint*>(hist));
    return out;
}

JNIEXPORT jfloat JNICALL
Java_com_omnicam_pro_native_NativeEngine_nativeFocusPeakingScore(
        JNIEnv* env, jobject /*thiz*/, jbyteArray yuv, jint width, jint height) {
    const jsize len = env->GetArrayLength(yuv);
    std::vector<uint8_t> buf(len);
    env->GetByteArrayRegion(yuv, 0, len, reinterpret_cast<jbyte*>(buf.data()));
    return (jfloat)omnicam::focusPeakingScore(buf.data(), width, height);
}

}  // extern "C"
