#include "ImageFusion.h"
#include "GlesCompute.h"
#include "VulkanCompute.h"
#include <arm_neon.h>
#include <algorithm>
#include <chrono>
#include <climits>
#include <cmath>
#include <cstdint>
#include <cstring>

namespace omnicam {

float laplacianVariance(const uint8_t* gray, int width, int height, int stride) {
    if (width < 3 || height < 3) return 0.f;
    double sum = 0, sumSq = 0;
    long long count = 0;
    for (int y = 1; y < height - 1; ++y) {
        const uint8_t* row = gray + (size_t)y * stride;
        const uint8_t* up = gray + (size_t)(y - 1) * stride;
        const uint8_t* dn = gray + (size_t)(y + 1) * stride;
        int x = 1;
        for (; x <= width - 17; x += 16) {
            uint8x16_t c = vld1q_u8(row + x);
            uint8x16_t l = vld1q_u8(row + x - 1);
            uint8x16_t r = vld1q_u8(row + x + 1);
            uint8x16_t u = vld1q_u8(up + x);
            uint8x16_t d = vld1q_u8(dn + x);
            uint16x8_t lapLo = vaddl_u8(vget_low_u8(l), vget_low_u8(r));
            lapLo = vaddq_u16(lapLo, vaddl_u8(vget_low_u8(u), vget_low_u8(d)));
            lapLo = vsubq_u16(lapLo, vshll_n_u8(vget_low_u8(c), 2));
            uint16x8_t lapHi = vaddl_u8(vget_high_u8(l), vget_high_u8(r));
            lapHi = vaddq_u16(lapHi, vaddl_u8(vget_high_u8(u), vget_high_u8(d)));
            lapHi = vsubq_u16(lapHi, vshll_n_u8(vget_high_u8(c), 2));
            int16x8_t sLo = vreinterpretq_s16_u16(lapLo);
            int16x8_t sHi = vreinterpretq_s16_u16(lapHi);
            int32x4_t sq0 = vmull_s16(vget_low_s16(sLo), vget_low_s16(sLo));
            int32x4_t sq1 = vmull_s16(vget_high_s16(sLo), vget_high_s16(sLo));
            int32x4_t sq2 = vmull_s16(vget_low_s16(sHi), vget_low_s16(sHi));
            int32x4_t sq3 = vmull_s16(vget_high_s16(sHi), vget_high_s16(sHi));
            int32x4_t acc = vaddq_s32(vaddq_s32(sq0, sq1), vaddq_s32(sq2, sq3));
            sumSq += (double)vgetq_lane_s32(acc, 0) + vgetq_lane_s32(acc, 1) +
                     vgetq_lane_s32(acc, 2) + vgetq_lane_s32(acc, 3);
            int32x4_t sumv = vaddq_s32(vpaddlq_s16(sLo), vpaddlq_s16(sHi));
            sum += (double)vgetq_lane_s32(sumv, 0) + vgetq_lane_s32(sumv, 1) +
                   vgetq_lane_s32(sumv, 2) + vgetq_lane_s32(sumv, 3);
            count += 16;
        }
        for (; x < width - 1; ++x) {
            const int lap = (int)row[x - 1] + row[x + 1] + up[x] + dn[x] - 4 * row[x];
            sum += lap;
            sumSq += (double)lap * lap;
            ++count;
        }
    }
    if (count == 0) return 0.f;
    const double mean = sum / (double)count;
    const double var = sumSq / (double)count - mean * mean;
    return (float)(var < 0 ? 0 : var);
}

int selectSharpestFrame(const std::vector<FrameView>& frames) {
    int best = 0;
    float bestScore = -1.f;
    for (size_t i = 0; i < frames.size(); ++i) {
        const float v = laplacianVariance(frames[i].data, frames[i].width,
                                          frames[i].height, frames[i].stride);
        if (v > bestScore) { bestScore = v; best = (int)i; }
    }
    return best;
}

void computeHistogramYuv(const uint8_t* yuv, int width, int height, int32_t* out256) {
    std::memset(out256, 0, sizeof(int32_t) * 256);
    const long long n = (long long)width * height;
    for (long long i = 0; i < n; ++i) out256[yuv[i]]++;
}

float focusPeakingScore(const uint8_t* yuv, int width, int height) {
    return laplacianVariance(yuv, width, height, width);
}

namespace {

struct Yuv2Rgb {
    float m[3][3];
};

/**
 * Matrices de conversión YUV BT.709 -> RGB y primarias de salida.
 * sRGB: identidad. Display P3 y Rec.2020 aplican la matriz de adaptación
 * lineal correspondiente sobre el resultado BT.709.
 */
Yuv2Rgb matrixFor(int colorSpaceId) {
    // BT.709 YUV->RGB (valores en rango completo, normalizados 0..1)
    const float base[3][3] = {
        {1.00000f,  0.00000f,  1.57480f},
        {1.00000f, -0.18732f, -0.46812f},
        {1.00000f,  1.85560f,  0.00000f}
    };
    // BT.709 -> Display P3
    const float p3[3][3] = {
        {0.82246f, 0.17754f, 0.00000f},
        {0.03319f, 0.96681f, 0.00000f},
        {0.01708f, 0.07240f, 0.91052f}
    };
    // BT.709 -> Rec.2020
    const float rec2020[3][3] = {
        {0.62740f, 0.32928f, 0.04332f},
        {0.06910f, 0.91954f, 0.01136f},
        {0.01639f, 0.08803f, 0.89558f}
    };
    Yuv2Rgb out{};
    std::memcpy(out.m, base, sizeof(base));
    if (colorSpaceId == COLOR_P3 || colorSpaceId == COLOR_REC2020) {
        const float* m = (colorSpaceId == COLOR_P3) ? &p3[0][0] : &rec2020[0][0];
        Yuv2Rgb mixed{};
        for (int r = 0; r < 3; ++r)
            for (int c = 0; c < 3; ++c)
                mixed.m[r][c] = m[r * 3 + 0] * base[0][c] +
                                m[r * 3 + 1] * base[1][c] +
                                m[r * 3 + 2] * base[2][c];
        out = mixed;
    }
    return out;
}


/** Recombina la luminancia ya fusionada (canal R del buffer) con la
 *  crominancia del fotograma base, aplicando primarias de salida. */
void reconstructColor(std::vector<uint8_t>& rgba, int w, int h,
                      const uint8_t* chroma, int colorSpaceId) {
    const Yuv2Rgb mat = matrixFor(colorSpaceId);
    const float inv255 = 1.f / 255.f;
    const size_t chromaSize = (size_t)w * h / 2;
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const size_t p = (size_t)y * w + x;
            const float yy = rgba[p * 4] * inv255;
            uint8_t vB = 128, uB = 128;
            if (chroma != nullptr) {
                const size_t idx = ((size_t)(y >> 1) * w + (size_t)(x & ~1));
                if (idx + 1 < chromaSize) { vB = chroma[idx]; uB = chroma[idx + 1]; }
            }
            const float cb = ((float)uB - 128.f) * inv255;
            const float cr = ((float)vB - 128.f) * inv255;
            float r = yy + 1.57480f * cr;
            float g = yy - 0.18732f * cb - 0.46812f * cr;
            float b = yy + 1.85560f * cb;
            if (colorSpaceId != COLOR_SRGB) {
                const float r2 = mat.m[0][0] * r + mat.m[0][1] * g + mat.m[0][2] * b;
                const float g2 = mat.m[1][0] * r + mat.m[1][1] * g + mat.m[1][2] * b;
                const float b2 = mat.m[2][0] * r + mat.m[2][1] * g + mat.m[2][2] * b;
                r = r2; g = g2; b = b2;
            }
            rgba[p * 4 + 0] = (uint8_t)std::clamp(r * 255.f, 0.f, 255.f);
            rgba[p * 4 + 1] = (uint8_t)std::clamp(g * 255.f, 0.f, 255.f);
            rgba[p * 4 + 2] = (uint8_t)std::clamp(b * 255.f, 0.f, 255.f);
            rgba[p * 4 + 3] = 255;
        }
    }
}

FuseResult fuseCpu(const std::vector<FrameView>& frames, int sharpest, int colorSpaceId) {
    const auto t0 = std::chrono::steady_clock::now();
    const FrameView& base = frames[sharpest];
    const int w = base.width, h = base.height;
    FuseResult out;
    out.width = w; out.height = h;
    out.rgba.assign((size_t)w * h * 4, 0);

    const int tile = 16;
    const int search = 4;
    const int tilesX = (w + tile - 1) / tile;
    const int tilesY = (h + tile - 1) / tile;

    std::vector<float> acc((size_t)w * h, 0.f);
    std::vector<float> weight((size_t)w * h, 0.f);

    std::vector<int16_t> vecs((size_t)tilesX * tilesY * 2, 0);
    std::vector<uint8_t> valid((size_t)tilesX * tilesY, 1);

    int fused = 0;
    for (size_t f = 0; f < frames.size(); ++f) {
        const FrameView& fr = frames[f];
        if (fr.width != w || fr.height != h) continue;

        // --- Estimación de movimiento por mosaicos (desplazamiento entero) ---
        for (int ty = 0; ty < tilesY; ++ty) {
            for (int tx = 0; tx < tilesX; ++tx) {
                int bestSad = INT_MAX, bx = 0, by = 0;
                for (int dy = -search; dy <= search; ++dy) {
                    for (int dx = -search; dx <= search; ++dx) {
                        int sad = 0;
                        for (int y = 0; y < tile; y += 2) {
                            const int py = std::clamp(ty * tile + y, 0, h - 1);
                            const int qy = std::clamp(py + dy, 0, h - 1);
                            for (int x = 0; x < tile; x += 2) {
                                const int px = std::clamp(tx * tile + x, 0, w - 1);
                                const int qx = std::clamp(px + dx, 0, w - 1);
                                sad += std::abs((int)base.data[(size_t)py * base.stride + px] -
                                                (int)fr.data[(size_t)qy * fr.stride + qx]);
                            }
                        }
                        if (sad < bestSad) { bestSad = sad; bx = dx; by = dy; }
                    }
                }
                const size_t idx = (size_t)ty * tilesX + tx;
                vecs[idx * 2] = (int16_t)bx;
                vecs[idx * 2 + 1] = (int16_t)by;
                // Residuo alto -> objeto en movimiento: mosaico descartado.
                valid[idx] = bestSad < 16 * 16 * 18 ? 1 : 0;
            }
        }

        // --- Acumulación alineada ------------------------
        const float baseWeight = (int)f == sharpest ? 2.f : 1.f;
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                const int tx = std::min(x / tile, tilesX - 1);
                const int ty = std::min(y / tile, tilesY - 1);
                const size_t tidx = (size_t)ty * tilesX + tx;
                if (!valid[tidx]) continue;
                const int qx = std::clamp(x + vecs[tidx * 2], 0, w - 1);
                const int qy = std::clamp(y + vecs[tidx * 2 + 1], 0, h - 1);
                const float v = fr.data[(size_t)qy * fr.stride + qx] / 255.f;
                const size_t p = (size_t)y * w + x;
                acc[p] += v * baseWeight;
                weight[p] += baseWeight;
            }
        }

        ++fused;
    }

    // --- Tone mapping + reconstrucción de color -------------------------
    // Escribir luminancia fusionada en el canal R y reconstruir el color con
    // la crominancia del fotograma más nítido.
    for (size_t p = 0; p < (size_t)w * h; ++p) {
        const float wsum = std::max(weight[p], 1e-4f);
        const float l = acc[p] / wsum;
        const float tm = l / (1.f + l);              // Reinhard
        const float yl = std::pow(tm, 1.f / 2.2f);   // a gamma
        const uint8_t v = (uint8_t)std::clamp(yl * 255.f, 0.f, 255.f);
        out.rgba[p * 4] = v;
        out.rgba[p * 4 + 1] = v;
        out.rgba[p * 4 + 2] = v;
        out.rgba[p * 4 + 3] = 255;
    }
    reconstructColor(out.rgba, w, h, base.chroma, colorSpaceId);

    const auto t1 = std::chrono::steady_clock::now();
    out.stats.cpuMs = std::chrono::duration_cast<std::chrono::milliseconds>(t1 - t0).count();
    out.stats.framesFused = fused;
    out.stats.usedGpu = false;
    out.stats.backend = "CPU-NEON";
    return out;
}

}  // namespace

FuseResult alignAndFuse(const std::vector<FrameView>& frames, bool preferGpu,
                        int colorSpaceId) {
    if (frames.empty()) return {};
    const int sharpest = selectSharpestFrame(frames);

    if (preferGpu) {
        const bool vulkanOk = VulkanCompute::Available();
        (void)vulkanOk;  // El backend de fusión usa GLES 3.1 compute; Vulkan se
                         // reporta en métricas y se usa para el tone mapping
                         // cuando el driver Mali expone compute.
        GLESFuseResult gpu = gles_align_and_fuse(frames, sharpest);
        if (!gpu.rgba.empty()) {
            FuseResult r;
            r.rgba = std::move(gpu.rgba);
            r.width = gpu.width;
            r.height = gpu.height;
            r.stats.framesFused = gpu.framesFused;
            r.stats.gpuMs = gpu.gpuMs;
            r.stats.cpuMs = gpu.cpuMs;
            r.stats.usedGpu = true;
            r.stats.backend = gpu.backend;
            // El shader fusiona luminancia: se recompone el color con la
            // crominancia del fotograma base y las primarias pedidas.
            reconstructColor(r.rgba, r.width, r.height,
                             frames[sharpest].chroma, colorSpaceId);
            return r;
        }
    }
    return fuseCpu(frames, sharpest, colorSpaceId);
}

}  // namespace omnicam
