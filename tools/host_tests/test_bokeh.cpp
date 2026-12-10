#include "Bokeh.h"
#include <cstdio>
#include <cstdint>
#include <cstdlib>
#include <vector>

// Fondo con textura fina (follaje simulado) y sujeto central con detalle.
// La métrica mide energía de alta frecuencia (|I(x+1)-I(x)|) en cada zona.
static double hfEnergy(const std::vector<uint8_t>& im, int W, int x0, int x1,
                       int y0, int y1) {
    double e = 0;
    int n = 0;
    for (int y = y0; y < y1; ++y)
        for (int x = x0; x < x1 - 1; ++x) {
            size_t p = ((size_t)y * W + x) * 4;
            e += std::abs((int)im[p + 4] - (int)im[p]);
            ++n;
        }
    return n ? e / n : 0.0;
}

int main() {
    const int W = 256, H = 192;
    std::vector<uint8_t> img((size_t)W * H * 4, 0);
    for (int y = 0; y < H; ++y) {
        for (int x = 0; x < W; ++x) {
            size_t p = ((size_t)y * W + x) * 4;
            const bool subject = (x > W / 3 && x < 2 * W / 3 && y > H / 4 && y < 3 * H / 4);
            if (subject) {
                int v = (((x / 2) + (y / 2)) % 2) ? 230 : 25;   // detalle fino
                img[p] = img[p + 1] = img[p + 2] = (uint8_t)v;
            } else {
                int v = (((x / 2) + (y / 2)) % 2) ? 170 : 60;   // follaje/textura
                img[p] = (uint8_t)v;
                img[p + 1] = (uint8_t)(v * 2 / 3);
                img[p + 2] = 120;
            }
            img[p + 3] = 255;
        }
    }

    const int bx0 = 4, bx1 = W / 4, by0 = 4, by1 = H - 4;
    const int sx0 = W / 3 + 4, sx1 = 2 * W / 3 - 4, sy0 = H / 4 + 4, sy1 = 3 * H / 4 - 4;
    const std::vector<uint8_t> pristine = img;   // copia sin procesar
    const double bgBefore = hfEnergy(img, W, bx0, bx1, by0, by1);
    const double subjBefore = hfEnergy(img, W, sx0, sx1, sy0, sy1);

    omnicam::applyBokeh(img.data(), W, H, 0.95f, 0.25f, nullptr);

    const double bgAfter = hfEnergy(img, W, bx0, bx1, by0, by1);
    const double subjAfter = hfEnergy(img, W, sx0, sx1, sy0, sy1);

    printf("fondo  : HF antes=%.2f despues=%.2f (reduccion %.0f%%)\n",
           bgBefore, bgAfter, 100.0 * (bgBefore - bgAfter) / bgBefore);
    printf("sujeto : HF antes=%.2f despues=%.2f (cambio %.1f%%)\n",
           subjBefore, subjAfter, 100.0 * (subjAfter - subjBefore) / subjBefore);

    const bool bgBlurred = bgAfter < bgBefore * 0.9;
    const bool subjectKept = subjAfter > subjBefore * 0.85;
    printf("fondo desenfocado: %s | sujeto preservado: %s\n",
           bgBlurred ? "OK" : "FAIL", subjectKept ? "OK" : "FAIL");

    // Apertura cerrada (f/16) => el desenfoque debe ser mucho menor.
    std::vector<uint8_t> img16 = pristine;
    omnicam::applyBokeh(img16.data(), W, H, 16.f, 0.25f, nullptr);
    const double bg16 = hfEnergy(img16, W, bx0, bx1, by0, by1);
    printf("f/16   : HF fondo=%.2f (>= f/0.95 => %s)\n", bg16,
           bg16 > bgAfter ? "OK" : "FAIL");

    return (bgBlurred && subjectKept && bg16 > bgAfter) ? 0 : 1;
}
