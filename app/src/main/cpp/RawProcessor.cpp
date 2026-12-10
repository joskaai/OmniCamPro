#include "RawProcessor.h"
#include <android/log.h>
#include <algorithm>
#include <cstdio>
#include <cstring>
#include <cstdint>
#include <initializer_list>
#include <vector>

#define LOG_TAG "OmniCam/DNG"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace omnicam {
namespace {

constexpr uint16_t T_BYTE = 1, T_ASCII = 2, T_SHORT = 3, T_LONG = 4,
                   T_RATIONAL = 5, T_SRATIONAL = 10;

struct Entry {
    uint16_t tag;
    uint16_t type;
    uint32_t count;
    std::vector<uint8_t> payload;
};

void put16(std::vector<uint8_t>& v, uint16_t x) {
    v.push_back((uint8_t)(x & 0xFF));
    v.push_back((uint8_t)(x >> 8));
}
void put32(std::vector<uint8_t>& v, uint32_t x) {
    v.push_back((uint8_t)(x & 0xFF));
    v.push_back((uint8_t)((x >> 8) & 0xFF));
    v.push_back((uint8_t)((x >> 16) & 0xFF));
    v.push_back((uint8_t)((x >> 24) & 0xFF));
}

Entry eShort(uint16_t tag, std::initializer_list<uint16_t> vals) {
    Entry e{tag, T_SHORT, (uint32_t)vals.size(), {}};
    for (uint16_t v : vals) put16(e.payload, v);
    return e;
}
Entry eLong(uint16_t tag, std::initializer_list<uint32_t> vals) {
    Entry e{tag, T_LONG, (uint32_t)vals.size(), {}};
    for (uint32_t v : vals) put32(e.payload, v);
    return e;
}
Entry eByte(uint16_t tag, std::initializer_list<uint8_t> vals) {
    Entry e{tag, T_BYTE, (uint32_t)vals.size(), {}};
    for (uint8_t v : vals) e.payload.push_back(v);
    return e;
}
Entry eAscii(uint16_t tag, const char* s) {
    const size_t n = std::strlen(s);
    Entry e{tag, T_ASCII, (uint32_t)n + 1, {}};
    e.payload.assign(s, s + n + 1);
    return e;
}
Entry eSRational(uint16_t tag, std::initializer_list<int32_t> nums) {
    Entry e{tag, T_SRATIONAL, (uint32_t)nums.size(), {}};
    for (int32_t n : nums) { put32(e.payload, (uint32_t)n); put32(e.payload, 1); }
    return e;
}
Entry eRational(uint16_t tag, std::initializer_list<uint32_t> nums) {
    Entry e{tag, T_RATIONAL, (uint32_t)nums.size(), {}};
    for (uint32_t n : nums) { put32(e.payload, n); put32(e.payload, 1); }
    return e;
}

}  // namespace

bool packRawTo16(const uint8_t* raw, int width, int height, int bitsPerSample, uint8_t* out) {
    const size_t pixels = (size_t)width * height;
    if (bitsPerSample != 10 && bitsPerSample != 12 && bitsPerSample != 14) {
        std::memcpy(out, raw, pixels * 2);
        return true;
    }
    // RAW_SENSOR de Android entrega 16 bits con los N bits significativos
    // en los bits altos; se normaliza al rango completo de 16 bits.
    const int shift = 16 - bitsPerSample;
    const uint16_t* in = reinterpret_cast<const uint16_t*>(raw);
    uint16_t* o = reinterpret_cast<uint16_t*>(out);
    const uint32_t maxVal = (1u << bitsPerSample) - 1u;
    for (size_t i = 0; i < pixels; ++i) {
        const uint32_t v = in[i] >> shift;
        o[i] = (uint16_t)((v * 65535u) / maxVal);
    }
    return true;
}

bool writeDng16(const uint8_t* raw, int width, int height, const char* path,
                const char* make, const char* model,
                uint16_t whiteLevel, uint16_t blackLevel) {
    if (!raw || width <= 0 || height <= 0 || !path) return false;
    const uint32_t dataBytes = (uint32_t)width * (uint32_t)height * 2;

    std::vector<Entry> entries;
    entries.push_back(eLong(256, {(uint32_t)width}));             // ImageWidth
    entries.push_back(eLong(257, {(uint32_t)height}));            // ImageLength
    entries.push_back(eShort(258, {16}));                         // BitsPerSample
    entries.push_back(eShort(259, {1}));                          // Compression = none
    entries.push_back(eShort(262, {32803}));                      // Photometric = CFA
    entries.push_back(eAscii(271, make ? make : "MediaTek"));     // Make
    entries.push_back(eAscii(272, model ? model : "Dimensity"));  // Model
    entries.push_back(eShort(274, {1}));                          // Orientation
    entries.push_back(eLong(277, {1}));                           // SamplesPerPixel
    entries.push_back(eLong(278, {(uint32_t)height}));            // RowsPerStrip
    entries.push_back(eShort(284, {1}));                          // PlanarConfig
    entries.push_back(eShort(33421, {2, 2}));                     // CFARepeatPatternDim
    entries.push_back(eByte(33422, {0, 1, 1, 2}));                // CFAPattern RGGB
    entries.push_back(eByte(50706, {1, 4, 0, 0}));                // DNGVersion 1.4
    entries.push_back(eByte(50707, {1, 1, 0, 0}));                // DNGBackwardVersion
    entries.push_back(eAscii(50708, model ? model : "OmniCam Sensor"));
    entries.push_back(eShort(50711, {1}));                        // CFALayout
    entries.push_back(eLong(50717, {(uint32_t)whiteLevel}));      // WhiteLevel
    entries.push_back(eSRational(50721,
        {185, -74, -23, -45, 148, -12, 1, -22, 78}));             // ColorMatrix1
    entries.push_back(eRational(50728, {1, 1, 1}));               // AsShotNeutral
    entries.push_back(eShort(50778, {21}));                       // CalibrationIlluminant1 D65
    {
        Entry e{50714, T_SHORT, 1, {}};                            // BlackLevel
        put16(e.payload, blackLevel);
        entries.push_back(e);
    }

    auto byTag = [](const Entry& a, const Entry& b) { return a.tag < b.tag; };
    std::sort(entries.begin(), entries.end(), byTag);

    const uint32_t ifdOffset = 8;
    const uint32_t ifdSize = 2 + 12 * (uint32_t)entries.size() + 4;
    uint32_t cursor = (ifdOffset + ifdSize + 3u) & ~3u;

    // StripOffsets (273) y StripByteCounts (279) se resuelven dos pasadas:
    // primero se calculan offsets externos asumiendo su presencia.
    entries.push_back(eLong(273, {0}));
    entries.push_back(eLong(279, {dataBytes}));
    std::sort(entries.begin(), entries.end(), byTag);

    std::vector<uint32_t> extOffset(entries.size(), 0);
    cursor = (ifdOffset + 2 + 12 * (uint32_t)entries.size() + 4 + 3u) & ~3u;
    for (size_t i = 0; i < entries.size(); ++i) {
        if (entries[i].payload.size() > 4) {
            extOffset[i] = cursor;
            cursor += (uint32_t)((entries[i].payload.size() + 3u) & ~3u);
        }
    }
    const uint32_t stripOffset = cursor;
    for (auto& e : entries) {
        if (e.tag == 273) { e.payload.clear(); put32(e.payload, stripOffset); }
    }

    FILE* f = std::fopen(path, "wb");
    if (!f) { LOGW("No se pudo abrir %s", path); return false; }

    std::vector<uint8_t> buf;
    buf.push_back('I'); buf.push_back('I');
    put16(buf, 42);
    put32(buf, ifdOffset);
    put16(buf, (uint16_t)entries.size());
    for (size_t i = 0; i < entries.size(); ++i) {
        const Entry& e = entries[i];
        put16(buf, e.tag);
        put16(buf, e.type);
        put32(buf, e.count);
        if (e.payload.size() <= 4) {
            uint8_t inlineVal[4] = {0, 0, 0, 0};
            std::memcpy(inlineVal, e.payload.data(), e.payload.size());
            buf.insert(buf.end(), inlineVal, inlineVal + 4);
        } else {
            put32(buf, extOffset[i]);
        }
    }
    put32(buf, 0);  // siguiente IFD

    for (size_t i = 0; i < entries.size(); ++i) {
        if (entries[i].payload.size() <= 4) continue;
        while (buf.size() < extOffset[i]) buf.push_back(0);
        buf.insert(buf.end(), entries[i].payload.begin(), entries[i].payload.end());
    }
    while (buf.size() < stripOffset) buf.push_back(0);

    std::fwrite(buf.data(), 1, buf.size(), f);
    std::fwrite(raw, 1, dataBytes, f);
    const bool ok = (std::fclose(f) == 0);
    return ok;
}

}  // namespace omnicam
