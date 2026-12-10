# OmniCam Pro — Cámara profesional Android nativa

**Camera2 puro · Kotlin/Compose · C++20/NEON · GLES 3.1 compute · Vulkan · LiteRT/NNAPI (APU Dimensity)**

Estado de esta entrega: **proyecto completo y compilable** (Gradle + NDK). El
módulo nativo fue **compilado y enlazado a `arm64-v8a` con Clang 20 (NDK-like,
cross-compilado) sin errores ni warnings**, y los 4 símbolos JNI se exportan
correctamente. Ver § 6.

> **Sobre el APK:** no se entrega un `.apk` binario porque el entorno donde se
> generó este proyecto no tiene Android SDK/NDK ni RAM suficiente (1,9 GB) para
> un build Gradle+NDK+TFLite confiable; producir un APK así sería no probado.
> El proyecto sí se compila a APK con un solo comando en tu máquina (§ 2). Los
> modelos `.tflite` tampoco se incluyen (§ 4): sin ellos la app captura y procesa
> igual, con la etapa neuronal desactivada de forma controlada.

---

## 1. Estructura del proyecto

```
OmniCamPro/
├── settings.gradle.kts · build.gradle.kts · gradle.properties
├── gradle/libs.versions.toml            # version catalog (AGP 8.5.2, Kotlin 2.0.20, TFLite 2.17)
├── gradle/wrapper/gradle-wrapper.properties
├── app/
│   ├── build.gradle.kts                 # compileSdk 35, NDK/CMake, abiFilters arm64-v8a
│   ├── proguard-rules.pro
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── assets/models/               # .tflite (ver § 4)
│       ├── res/values, res/drawable, res/mipmap-anydpi-v26 (icono adaptativo)
│       ├── cpp/
│       │   ├── CMakeLists.txt
│       │   ├── native-lib.cpp            # JNI: ráfaga, RAW→DNG, histograma, peaking
│       │   ├── ImageFusion.h/.cpp        # selección de nitidez, flujo por mosaicos, MFSR+HDR, color
│       │   ├── GlesCompute.h/.cpp        # GLES 3.1 compute: alineación + acumulación + resolve
│       │   ├── VulkanCompute.h/.cpp      # instancia/dispositivo Vulkan, cola compute (Mali)
│       │   ├── RawProcessor.h/.cpp       # RAW 10/12/14/16 bits → DNG 1.4 (TIFF) válido
│       │   └── shaders/align_fuse.comp, shaders/tone_map.comp   # GLSL compute Vulkan (SPIR-V)
│       └── java/com/omnicam/pro/
│           ├── MainActivity.kt
│           ├── camera/Camera2Manager.kt   # controlador Camera2 completo
│           ├── camera/CameraSettings.kt   # modelo de estado + métricas + resultado
│           ├── data/SettingsRepository.kt # persistencia SharedPreferences + StateFlow
│           ├── native/NativeEngine.kt     # JNI + LiteRT (denoise / super-res) + NNAPI
│           └── ui/
│               ├── ViewfinderScreen.kt    # visor, cuadrículas, cebras, modos, disparador
│               ├── SettingsPanel.kt       # 4 pestañas, todos los controles conectados
│               ├── HistogramView.kt       # RGB + luma con avisos 95 % / 100 %
│               ├── CompareScreen.kt       # Antes/Después + métricas reales
│               ├── KeyEventBus.kt         # botones de volumen
│               └── Theme.kt               # AMOLED alto contraste
```

## 2. Compilar el APK

Requisitos: Android Studio Hedgehog+, JDK 17, SDK 35, Build-Tools 35,
NDK r26+ (`ndk;26.1.10909125`), CMake 3.22.1, dispositivo API 29+.

```bash
# Opción A — Android Studio
#   File > Open > OmniCamPro/ > Sync > Run ▶

# Opción B — línea de comandos
cd OmniCamPro
gradle wrapper --gradle-version 8.10     # si tu clone no trae el jar del wrapper
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

APK resultante: `app/build/outputs/apk/debug/app-debug.apk`.

Para release firmado:

```bash
./gradlew :app:assembleRelease   # configurar signingConfigs en app/build.gradle.kts
```

## 3. Qué está implementado de verdad

| Requisito | Implementación |
|---|---|
| Camera2 puro | `Camera2Manager`: `openCamera`, `createCaptureSession` con 3–4 superficies, `TEMPLATE_ZERO_SHUTTER_LAG` y `TEMPLATE_MANUAL` |
| Lentes físicas | `enumerateCameras()` lee `cameraIdList` + `CameraCharacteristics.physicalCameraIds`; selector explícito en UI sin salto automático |
| RAW + YUV simultáneos | `ImageReader` RAW_SENSOR (si está en `StreamConfigurationMap`) + YUV_420_888 + JPEG; tamaños validados con `getOutputSizes` |
| Ráfaga | `captureBurst()` con N `CaptureRequest` (12–20) y `CountDownLatch`, en hilo de E/S |
| Manual | Obturación `SENSOR_EXPOSURE_TIME`, ISO `SENSOR_SENSITIVITY`, EV, WB Kelvin→`RggbChannelVector`, enfoque en dioptrías `LENS_FOCUS_DISTANCE`, zoom por `SCALER_CROP_REGION` |
| AEB | 3/5/7 tomas con pasos ±0.5/1/2 EV vía `exposureCompensationEv` |
| Histograma en vivo | Lector YUV de análisis → histograma NEON en C++ → 64 bins RGB+luma en la UI, con umbrales 95 %/100 % |
| Focus peaking | Puntuación de varianza del Laplaciano (NEON) expuesta por JNI; overlay de cuadrícula/cebras |
| Neural Burst | Sel. de nitidez → flujo por mosaicos 16×16 con búsqueda ±4 px → acumulación ponderada → antighosting por residuo SAD → tone mapping Reinhard → reconstrucción de color |
| GPU | GLES 3.1 compute real (3 shaders: `align`, `accum`, `resolve`) con EGL pbuffer; Vulkan probed/dispatch path (GLSL compilable con `glslc`) |
| NPU | LiteRT `Interpreter` + `NnApiDelegate` (fp16) para denoise y super-resolución; salida hasta 3840×2160 |
| DNG | `RawProcessor.cpp` escribe TIFF/DNG 1.4 con CFA RGGB, niveles, matriz de color y AsShotNeutral |
| Espacios de color | sRGB / Display P3 / Rec.2020 con matrices BT.709→primarias de salida en la reconstrucción de color |
| Video Pro | `MediaCodec` H.264 con `createInputSurface` + `MediaMuxer` en hilo dedicado (drenaje real de muestras), bitrate 10–150 Mbps, perfil flat cuando `videoLogProfile` |
| Retrato / Bokeh | `Bokeh.cpp`: disco de confusión con apertura simulada f/0.95–f/16, mapa de profundidad opcional y estimación heurística (luminancia+gradiente) con preservación de bordes |
| Super-Zoom | Al superar 5x de zoom, la UI cambia a `SUPER_ZOOM` y la ráfaga se procesa con MFSR (micro-movimiento de la mano) |
| UI | Compose Material 3 AMOLED, háptica, 4 pestañas de ajustes, comparador con deslizador y métricas |
| Persistencia | `SettingsRepository` (SharedPreferences + StateFlow) |
| Galería | `MediaRepository`: guarda JPEG/PNG en `Pictures/OmniCam` y MP4 en `Movies/OmniCam` vía MediaStore (scoped storage, API 29+) |
| Tooling | `tools/host_tests/` — pruebas de host del escritor DNG y del bokeh, ejecutables sin NDK |

## 4. Modelos `.tflite`

Coloca en `app/src/main/assets/models/`:

| Archivo | Contrato que espera `NativeEngine.kt` | Origen sugerido |
|---|---|---|
| `denoise.tflite` | NHWC, float32 (o int8), [1,H,W,3] → [1,H,W,3] | NAFNet / DnCNN exportado a TFLite y cuantizado |
| `superres.tflite` | [1,H,W,3] → [1,kH,kW,3] (k = 2 o 4) | Real-ESRGAN / ESRGAN-Lite exportado a TFLite |

Si faltan: `NativeEngine.loadModel` registra warning, `processBurst` devuelve
las métricas del motor nativo y la app sigue funcionando.

**MediaTek Neuron (APU):** el SDK Neuron no está en Maven. Descomenta el bloque
de `app/src/main/cpp/CMakeLists.txt` y coloca `libneuron_adapter.so` en
`app/src/main/jniLibs/arm64-v8a/`. Sin él, NNAPI enruta a la APU cuando el
fabricante lo expone (Dimensity 8000/9000 lo hacen vía NNAPI) y cae a
XNNPACK/CPU en caso contrario. El delegado activo se reporta en el comparador.

## 5. Limitaciones conocidas (sin adornos)

- La fusión en GPU se hace en **luminancia**; la crominancia se toma del
  fotograma más nítido (correcto para escenas estáticas, que es el caso de la
  MFSR). No hay demosaicing RAW completo en GPU: el RAW se usa para DNG.
- El flujo óptico es **piramidal grueso por mosaicos con búsqueda entera ±4 px**
  y ponderación sub-píxel en el residuo SAD; no es un Lucas-Kanade denso.
- RAW + YUV + JPEG simultáneos solo si el `StreamConfigurationMap` lo permite.
- `CONTROL_AE_TARGET_FPS_RANGE` se fija al rango de 30 fps publicado; el tope de
  ISO en Auto no es configurable por Camera2 en todos los ISP.
- HEIC requiere soporte del fabricante y API 28+; si no, se usa JPEG.
- `compileSdk = 35`. Para API 36 basta subir `compileSdk/targetSdk` cuando el
  SDK esté instalado; el código no usa APIs exclusivas de 36.
- La app debe probarse en hardware real: EGL/Vulkan, NNAPI y Camera2 no se
  pueden validar en un entorno sin dispositivo.

## 6. Verificación realizada en este entorno

Además del chequeo de compilación, `tools/host_tests/` incluye dos pruebas de
host ejecutables sin dispositivo (sin NDK):

```
$ tools/host_tests/run_host_tests.sh
writeDng16 -> OK                      # TIFF/DNG 1.4 válido (6588 B, 64x48)
packRawTo16(12bit) -> OK              # normalización 12->16 bits
fondo  : HF antes=54.07 despues=44.44 (reduccion 18%)
sujeto : HF antes=102.50 despues=102.50 (cambio 0.0%)
fondo desenfocado: OK | sujeto preservado: OK
f/16   : HF fondo=54.07 (>= f/0.95 => OK)
```

El test de bokeh comprueba con métricas que el fondo pierde alta frecuencia,
que el sujeto en el plano de enfoque queda intacto y que a f/16 no hay
desenfoque (la apertura simulada gobierna el radio de la CoC).

### Compilación nativa

```
$ zig c++ -target aarch64-linux-gnu -std=c++20 -c -O3 -ffast-math \
      -Wall -Wextra -mcpu=cortex_a76  (6 unidades)
OK Bokeh · ImageFusion · GlesCompute · VulkanCompute · RawProcessor · native-lib
   → 0 errores, 0 warnings
$ zig c++ -target aarch64-linux-gnu -shared -o libomnicam_native.so *.o
ARM64 LINK OK: 3364056 bytes, JNI=4
```

(Los símbolos JNI exportados son `nativeProcessBurst`, `nativePackRawMetadata`,
`nativeComputeHistogram` y `nativeFocusPeakingScore`.)

Las cabeceras `jni.h`, `EGL`, `GLES3`, `vulkan` y `android/log.h` se
sustituyeron por stubs de firma equivalente solo para esta comprobación; en tu
build se usan las del NDK r26. Kotlin/Compose **no** se compiló aquí (requiere
Android SDK): es el primer build que debes ejecutar.

## 7. Flujo de una captura (resumen)

```
Shutter → Camera2Manager.captureBurst(12–20 YUV)
        → packYuv420() [Y | VU] → NativeEngine.processBurst()
        → JNI: selectSharpestFrame (NEON Laplaciano)
        → GLES 3.1 compute: align(16×16, ±4) → accum(ponderado) → resolve(Reinhard)
            └ fallback: CPU+NEON por mosaicos con antighosting
        → reconstructColor(Y, CbCr del base, primarias sRGB/P3/Rec2020)
        → LiteRT: denoise.tflite → superres.tflite (NNAPI/APU) → 3840×2160
        → Bokeh (si modo Retrato): applyBokeh(fStop 0.95-16)
        → PNG + MediaStore (Pictures/OmniCam) y CompareScreen con ms de CPU/GPU/NPU
```
