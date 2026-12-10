#include "Bokeh.h"
#include <algorithm>
#include <cmath>
#include <cstring>
#include <vector>

namespace omnicam {
namespace {

// Máscara de disco precalculada para un radio entero.
struct DiscMask {
    int radius = 0;
    std::vector<std::pair<int, int>> offsets;
};

const DiscMask& discFor(int radius) {
    static std::vector<DiscMask> cache;
    if (radius < 0) radius = 0;
    if ((int)cache.size() > radius) return cache[radius];
    cache.resize(radius + 1);
    for (int r = 0; r <= radius; ++r) {
        DiscMask& m = cache[r];
        m.radius = r;
        for (int dy = -r; dy <= r; ++dy) {
            for (int dx = -r; dx <= r; ++dx) {
                if (dx * dx + dy * dy <= r * r) m.offsets.emplace_back(dx, dy);
            }
        }
    }
    return cache[radius];
}

// Estimación de profundidad heurística: el sujeto enfocado suele estar
// centrado y con gradiente alto; el fondo, desenfocado y hacia los bordes.
std::vector<float> estimateDepth(const uint8_t* rgba, int w, int h) {
    std::vector<float> depth((size_t)w * h, 0.5f);
    const float cx = w * 0.5f, cy = h * 0.5f;
    const float maxR = std::sqrt(cx * cx + cy * cy);
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const size_t p = (size_t)y * w + x;
            // Gradiente de luminancia local (3x3)
            const int xm = std::max(x - 1, 0), xp = std::min(x + 1, w - 1);
            const int ym = std::max(y - 1, 0), yp = std::min(y + 1, h - 1);
            auto luma = [&](int px, int py) {
                const uint8_t* q = rgba + ((size_t)py * w + px) * 4;
                return 0.2126f * q[0] + 0.7152f * q[1] + 0.0722f * q[2];
            };
            const float gx = luma(xp, y) - luma(xm, y);
            const float gy = luma(x, yp) - luma(x, ym);
            const float grad = std::sqrt(gx * gx + gy * gy) / 255.f;
            const float dx = (x - cx) / maxR, dy = (y - cy) / maxR;
            const float radial = std::sqrt(dx * dx + dy * dy);   // 0 centro, 1 borde
            // Más gradiente y más centro => más cerca (profundidad menor).
            float d = 0.65f * radial + 0.35f * (1.f - std::min(grad * 4.f, 1.f));
            depth[p] = std::clamp(d, 0.f, 1.f);
        }
    }
    return depth;
}

}  // namespace

void applyBokeh(uint8_t* rgba, int w, int h, float fStop, float focusDepth,
                const float* depth) {
    if (!rgba || w <= 0 || h <= 0) return;
    const float f = std::clamp(fStop, 0.95f, 16.f);

    std::vector<float> local;
    if (depth == nullptr) {
        local = estimateDepth(rgba, w, h);
        depth = local.data();
    }

    // Radio máximo del desenfoque: proporcional a la apertura y al tamaño
    // de la imagen. f/0.95 => ~3.2% del lado corto; f/16 => ~0.2%.
    const float k = 0.032f * (0.95f / f);
    const int maxRadius = std::max(1, (int)(k * std::min(w, h)));

    // Copia de la imagen original: el desenfoque no debe realimentarse con
    // píxeles ya procesados (evita sangrado y artefactos de halo).
    std::vector<uint8_t> src(rgba, rgba + (size_t)w * h * 4);

    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            const size_t p = (size_t)y * w + x;
            const float d = depth[p];
            // Círculo de confusión con profundidad de campo explícita: dentro
            // de +-dofHalf del plano de enfoque no hay desenfoque; fuera, el
            // CoC crece linealmente y satura (disco completo).
            constexpr float kDofHalf = 0.22f;
            constexpr float kFeather = 0.18f;
            const float delta = std::fabs(d - focusDepth);
            const float coc = std::clamp((delta - kDofHalf) / kFeather, 0.f, 1.f);
            if (coc <= 0.f) continue;
            const int radius = (int)(maxRadius * coc);
            if (radius < 1) continue;

            const DiscMask& mask = discFor(radius);
            float sr = 0, sg = 0, sb = 0, sw = 0;
            for (const auto& off : mask.offsets) {
                const int sx = std::clamp(x + off.first, 0, w - 1);
                const int sy = std::clamp(y + off.second, 0, h - 1);
                const size_t q = (size_t)sy * w + sx;
                // Peso por similitud de profundidad: preserva bordes del sujeto.
                const float wq = 1.f / (1.f + 12.f * std::fabs(depth[q] - d));
                const uint8_t* s = src.data() + q * 4;
                sr += s[0] * wq; sg += s[1] * wq; sb += s[2] * wq; sw += wq;
            }
            if (sw <= 0.f) continue;
            uint8_t* o = rgba + p * 4;
            o[0] = (uint8_t)std::clamp(sr / sw, 0.f, 255.f);
            o[1] = (uint8_t)std::clamp(sg / sw, 0.f, 255.f);
            o[2] = (uint8_t)std::clamp(sb / sw, 0.f, 255.f);
            o[3] = 255;
        }
    }
}

}  // namespace omnicam
