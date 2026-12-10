#pragma once
#include <cstdint>
#include <string>

namespace omnicam {

// Carga dinámica de libvulkan.so y creación de un contexto compute.
// La aplicación funciona sin Vulkan (fallback GLES/CPU); este módulo expone
// utilidades para el backend Vulkan cuando el dispositivo Mali lo soporta.
class VulkanCompute {
public:
    static bool Available();
    static const char* DriverVersion();
};

}  // namespace omnicam
