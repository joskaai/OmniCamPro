cmake_minimum_required(VERSION 3.22.1)
project(omnicam_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(omnicam_native SHARED
        native-lib.cpp
        ImageFusion.cpp
        GlesCompute.cpp
        VulkanCompute.cpp
        RawProcessor.cpp
        Bokeh.cpp)

find_library(log-lib log)
find_library(android-lib android)
find_library(EGL-lib EGL)
find_library(GLES-lib GLESv3)
find_library(vulkan-lib vulkan)

target_link_libraries(omnicam_native
        ${log-lib}
        ${android-lib}
        ${EGL-lib}
        ${GLES-lib}
        ${vulkan-lib}
        jnigraphics
        dl)

# NEON para arm64
target_compile_options(omnicam_native PRIVATE
        -O3 -ffast-math -fvisibility=hidden
        -march=armv8-a+simd)
target_compile_definitions(omnicam_native PRIVATE OMNICAM_NEON=1)

# --- MediaTek Neuron (APU) -------------------------------------------------
# El SDK Neuron no está en Maven; si lo tienes, descomenta y ajusta la ruta:
# add_library(neuron_adapter SHARED IMPORTED)
# set_target_properties(neuron_adapter PROPERTIES IMPORTED_LOCATION
#         ${CMAKE_SOURCE_DIR}/../jniLibs/arm64-v8a/libneuron_adapter.so)
# target_link_libraries(omnicam_native neuron_adapter)
# target_compile_definitions(omnicam_native PRIVATE OMNICAM_NEURON=1)

# El backend Vulkan se resuelve por dlopen (libvulkan.so) en tiempo de
# ejecución; no requiere enlazado en build-time.
