#pragma once
#include <cstdint>
#include <vector>

namespace omnicam {

/**
 * Vista de un fotograma YUV_420_888 empaquetado por Kotlin como:
 *   [0 .. w*h)                plano Y (luminancia, filas contiguas)
 *   [w*h .. w*h + w*h/2)      plano VU intercalado (NV21: V0 U0 V1 U1 ...)
 */
struct FrameView {
    const uint8_t* data;      // plano Y
    int width;
    int height;
    int stride;
    const uint8_t* chroma;    // VU intercalado, w*h/2 bytes
};

struct FuseStats {
    int64_t cpuMs = 0;
    int64_t gpuMs = 0;
    int framesFused = 0;
    bool usedGpu = false;
    const char* backend = "CPU-NEON";
};

struct FuseResult {
    std::vector<uint8_t> rgba;  // RGBA8, width*height*4, ya en color
    int width = 0;
    int height = 0;
    FuseStats stats;
};

/** 0 = sRGB, 1 = Display P3, 2 = Rec.2020 */
enum ColorSpaceId { COLOR_SRGB = 0, COLOR_P3 = 1, COLOR_REC2020 = 2 };

/** Selecciona el fotograma más nítido por varianza del Laplaciano (NEON). */
int selectSharpestFrame(const std::vector<FrameView>& frames);

/**
 * Alinea por mosaicos (flujo piramidal grueso) y fusiona MFSR + HDR sobre la
 * luminancia; después promedia la crominancia de la ráfaga y convierte a RGB
 * en el espacio de color solicitado. Intenta GPU (GLES 3.1 compute) y cae a
 * CPU+NEON si no hay contexto acelerado.
 */
FuseResult alignAndFuse(const std::vector<FrameView>& frames, bool preferGpu,
                        int colorSpaceId);

/** Histograma de luminancia de un plano Y. */
void computeHistogramYuv(const uint8_t* yuv, int width, int height, int32_t* out256);

/** Puntuación de nitidez (varianza del Laplaciano) sobre el plano Y. */
float focusPeakingScore(const uint8_t* yuv, int width, int height);

float laplacianVariance(const uint8_t* gray, int width, int height, int stride);

}  // namespace omnicam
