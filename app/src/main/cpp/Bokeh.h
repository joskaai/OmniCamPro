#pragma once
#include <cstdint>
#include <vector>

namespace omnicam {

/**
 * Bokeh computacional: desenfoque de disco (Circle of Confusion) con
 * preservación de bordes.
 *
 * @param rgba        imagen RGBA8 de entrada (se procesa in situ)
 * @param w,h         dimensiones
 * @param fStop       apertura simulada (0.95 .. 16). Menor f => más desenfoque
 * @param focusDepth  profundidad enfocada normalizada 0..1
 * @param depth       mapa de profundidad 0..1 (w*h) o nullptr
 *
 * Si no hay mapa de profundidad se usa una estimación local basada en
 * luminancia + gradiente (sujeto enfocado = alto contraste en el centro),
 * documentada como heurística: no sustituye a un modelo de profundidad NPU.
 */
void applyBokeh(uint8_t* rgba, int w, int h, float fStop, float focusDepth,
                const float* depth);

}  // namespace omnicam
