#include "RawProcessor.h"
#include <cstdio>
#include <cstdint>
#include <vector>

int main() {
    const int W = 64, H = 48;
    std::vector<uint8_t> raw((size_t)W * H * 2);
    uint16_t* p = reinterpret_cast<uint16_t*>(raw.data());
    for (int y = 0; y < H; ++y)
        for (int x = 0; x < W; ++x) {
            int base = (x * 4 + y * 6) % 4096;
            if ((x & 1) == 0 && (y & 1) == 0) base = base * 3 % 4096;
            else if ((x & 1) == 1 && (y & 1) == 1) base = base / 2;
            p[y * W + x] = (uint16_t)(base << 4);
        }
    bool ok = omnicam::writeDng16(raw.data(), W, H, "/tmp/hosttest/out.dng",
                                  "MediaTek", "Dimensity 9300", 65535, 64);
    printf("writeDng16 -> %s\n", ok ? "OK" : "FAIL");

    std::vector<uint8_t> in12((size_t)W * H * 2), out16((size_t)W * H * 2);
    uint16_t* q = reinterpret_cast<uint16_t*>(in12.data());
    for (size_t i = 0; i < (size_t)W * H; ++i) q[i] = (uint16_t)((i % 4096) << 4);
    bool ok2 = omnicam::packRawTo16(in12.data(), W, H, 12, out16.data());
    uint16_t* o = reinterpret_cast<uint16_t*>(out16.data());
    printf("packRawTo16(12bit) -> %s  [0]=%u [4095]=%u [4096]=%u\n",
           ok2 ? "OK" : "FAIL", o[0], o[4095], o[4096]);
    return (ok && ok2) ? 0 : 1;
}
