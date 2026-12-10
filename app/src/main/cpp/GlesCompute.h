#pragma once
#include "ImageFusion.h"
#include <cstdint>
#include <vector>

namespace omnicam {

// Resultado del backend GPU (sin dependencia circular con FuseStats).
struct GLESFuseResult {
    std::vector<uint8_t> rgba;
    int width = 0;
    int height = 0;
    int framesFused = 0;
    int64_t gpuMs = 0;
    int64_t cpuMs = 0;
    const char* backend = "GLES31-compute";
};

// Backend OpenGL ES 3.1 compute: alineación por mosaicos + fusión MFSR.
// Devuelve rgba vacío si no hay contexto GLES 3.1 o si el shader falla,
// en cuyo caso ImageFusion cae a CPU+NEON.
GLESFuseResult gles_align_and_fuse(const std::vector<FrameView>& frames, int sharpestIndex);

}  // namespace omnicam
