#pragma once
#include <cstdint>

namespace omnicam {

// Escribe un DNG (TIFF/DNG 1.4) válido a partir de un buffer RAW_SENSOR
// empaquetado a 16 bits por píxel, con metadatos mínimos requeridos por la
// especificación DNG (CFA RGGB, niveles de negro/blanco, matriz de color,
// neutral de balance de blancos).
bool writeDng16(const uint8_t* raw, int width, int height,
                const char* path, const char* make, const char* model,
                uint16_t whiteLevel = 65535, uint16_t blackLevel = 0);

// Empaqueta un buffer RAW de 10/12/14 bits (MIPI packed) a 16 bits LE.
bool packRawTo16(const uint8_t* raw, int width, int height, int bitsPerSample,
                 uint8_t* out);

}  // namespace omnicam
