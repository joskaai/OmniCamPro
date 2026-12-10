package com.omnicam.pro.camera

/** Modos de la barra inferior. */
enum class CameraMode { FOTO, PRO, RETRATO, NOCHE, SUPER_ZOOM, VIDEO_PRO }

/** Formato de salida de foto. */
enum class OutputFormat { JPEG, HEIC, RAW_DNG, RAW_JPEG }

/** Espacio de color de salida. */
enum class ColorSpace { SRGB, DISPLAY_P3, REC2020 }

/** Medición de luz. */
enum class MeteringMode { MATRIX, CENTER_WEIGHTED, SPOT }

/** Modo de enfoque. */
enum class FocusMode { CAF, SAF, MANUAL, FACE_TRACK }

/** Estabilización. */
enum class Stabilization { OIS, EIS, HYBRID, OFF }

/** Cuadrícula del visor. */
enum class GridType { NONE, THIRDS, GOLDEN, FIBONACCI, LEVEL }

/**
 * Estado completo de ajustes. Cada campo se aplica en
 * [Camera2Manager.applySettings] sobre un `CaptureRequest.Builder`
 * o se pasa al pipeline nativo vía [com.omnicam.pro.native.NativeEngine].
 */
data class CameraSettings(
    val mode: CameraMode = CameraMode.FOTO,
    val physicalCameraId: String? = null,
    val zoomRatio: Float = 1f,
    // Exposición
    val exposureTimeNs: Long? = null,          // null = auto
    val iso: Int? = null,                      // null = auto
    val maxIsoAuto: Int = 6400,
    val exposureCompensationEv: Float = 0f,    // -4..+4 paso 0.1
    val meteringMode: MeteringMode = MeteringMode.MATRIX,
    val aebEnabled: Boolean = false,
    val aebShots: Int = 3,                     // 3, 5 o 7
    val aebStepEv: Float = 1f,                 // 0.5, 1.0 o 2.0
    // Enfoque / óptica
    val focusMode: FocusMode = FocusMode.CAF,
    val focusDistanceDiopters: Float = 0f,     // 0..10 (manual)
    val stabilization: Stabilization = Stabilization.HYBRID,
    // Color / formato
    val whiteBalanceKelvin: Int = 5500,        // 2000..10000
    val wbGreenMagenta: Int = 0,               // -50..+50
    val outputFormat: OutputFormat = OutputFormat.JPEG,
    val jpegQuality: Int = 95,                 // 85..100
    val colorSpace: ColorSpace = ColorSpace.SRGB,
    val sharpness: Int = 50,                   // 0..100 -> EDGE_MODE
    val noiseReduction: Int = 50,              // 0..100 -> NOISE_REDUCTION_MODE
    val saturation: Int = 50,
    val contrast: Int = 50,
    // Interfaz / hardware
    val gridType: GridType = GridType.THIRDS,
    val maxBrightness: Boolean = true,
    val volumeKeyAction: VolumeKeyAction = VolumeKeyAction.SHUTTER,
    // Video
    val videoBitrateMbps: Int = 100,           // hasta 150
    val videoLogProfile: Boolean = false,
    // Retrato
    val apertureF: Float = 1.8f,               // f/0.95 .. f/16 simulada
    // Neural Burst
    val burstFrameCount: Int = 16,             // 12..20
    val neuralBurstEnabled: Boolean = true,
    val superResolution4K: Boolean = true
)

enum class VolumeKeyAction { SHUTTER, ZOOM, FOCUS }

/** Métricas en vivo que publica el manager (histograma, exposición, etc.). */
data class LiveMetrics(
    val histogramR: IntArray = IntArray(64),
    val histogramG: IntArray = IntArray(64),
    val histogramB: IntArray = IntArray(64),
    val histogramLuma: IntArray = IntArray(64),
    val exposureTimeNs: Long = 0L,
    val iso: Int = 0,
    val focusDistance: Float = 0f,
    val frameNumber: Long = 0L,
    val overexposed95: Boolean = false,
    val overexposed100: Boolean = false,
    val focusPeakingScore: Float = 0f
) {
    // IntArray rompe equals/hashCode de data class; se excluyen del contrato.
    override fun equals(other: Any?): Boolean = other is LiveMetrics &&
        exposureTimeNs == other.exposureTimeNs && iso == other.iso &&
        frameNumber == other.frameNumber
    override fun hashCode(): Int = exposureTimeNs.hashCode() * 31 + iso
}

/** Resultado del Neural Burst Engine. */
data class BurstResult(
    val outputPath: String,
    val baseFramePath: String,
    val processingMs: Long,
    val framesFused: Int,
    val delegateUsed: String,      // "NNAPI" | "NEURON" | "CPU" | "GPU"
    val cpuMs: Long,
    val gpuMs: Long,
    val npuMs: Long,
    val width: Int,
    val height: Int
)
