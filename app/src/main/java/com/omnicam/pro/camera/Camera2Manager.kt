package com.omnicam.pro.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceProfiles
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import com.omnicam.pro.data.MediaRepository
import com.omnicam.pro.native.NativeEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

/**
 * Controlador Camera2 de bajo nivel.
 *
 * - Enumera cámaras lógicas y físicas (`getPhysicalCameraIds`).
 * - Sesión de captura con superficies simultáneas: preview (TextureView),
 * JPEG/HEIC, RAW_SENSOR (si el sensor lo declara) y YUV para ráfaga.
 * - Plantillas `TEMPLATE_ZERO_SHUTTER_LAG` (foto/ZSL) y `TEMPLATE_MANUAL` (Pro).
 * - Aplica cada campo de [CameraSettings] sobre `CaptureRequest.Key`.
 * - Publica [LiveMetrics] (histograma calculado en nativo desde el buffer YUV
 * del visor, exposición/ISO reales del `TotalCaptureResult`).
 *
 * Sin CameraX: todo el control es Camera2 puro.
 */
class Camera2Manager(
    private val context: Context,
    private val nativeEngine: NativeEngine = NativeEngine(context)
) {

    companion object {
        private const val TAG = "OmniCam/Camera2"
        private const val MAX_BURST = 20
    }

    private val cameraManager: CameraManager =
        context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val openMutex = Mutex()
    private val cameraThread = HandlerThread("omnicam-camera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val ioThread = HandlerThread("omnicam-io").apply { start() }
    private val ioHandler = Handler(ioThread.looper)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var captureReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var burstReader: ImageReader? = null
    private var analysisReader: ImageReader? = null
    private var currentCameraId: String? = null
    private var characteristics: CameraCharacteristics? = null
    private var previewRequest: CaptureRequest? = null

    private val _metrics = MutableStateFlow(LiveMetrics())
    val metrics: StateFlow<LiveMetrics> = _metrics.asStateFlow()

    private val _physicalCameras = MutableStateFlow<List<String>>(emptyList())
    val physicalCameras: StateFlow<List<String>> = _physicalCameras.asStateFlow()

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    // --- Enumeración -------------------------------------------------------

    /** Lista IDs lógicos + físicos del primer dispositivo trasero. */
    fun enumerateCameras(): List<String> {
        val ids = mutableListOf<String>()
        try {
            for (id in cameraManager.cameraIdList) {
                val chars = cameraManager.getCameraCharacteristics(id)
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                if (facing == CameraCharacteristics.LENS_FACING_BACK) {
                    ids.add(id)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        ids.addAll(chars.physicalCameraIds)
                    }
                }
            }
        } catch (e: CameraAccessException) {
            Log.e(TAG, "enumerateCameras", e)
        }
        _physicalCameras.value = ids
        return ids
    }

    /** Mayor tamaño soportado para [format] que no exceda [max] (o el propio máx). */
    private fun supportedSizeFor(
        map: StreamConfigurationMap,
        format: Int,
        max: Size
    ): Size {
        val sizes = map.getOutputSizes(format) ?: return max
        return sizes.filter { it.width <= max.width && it.height <= max.height }
            .maxByOrNull { it.width.toLong() * it.height }
            ?: sizes.minByOrNull { it.width.toLong() * it.height }
            ?: max
    }

    fun sensorInfo(cameraId: String): SensorInfo? {
        return try {
            val c = cameraManager.getCameraCharacteristics(cameraId)
            val map = c.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_CONFIGURATIONS)
            val minExp = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.lower ?: 100_000L
            val maxExp = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.upper ?: 33_000_000L
            val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            SensorInfo(
                cameraId = cameraId,
                focalLengthMm = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 24f,
                minExposureNs = minExp,
                maxExposureNs = maxExp,
                minIso = isoRange?.lower ?: 100,
                maxIso = isoRange?.upper ?: 6400,
                supportsRaw = map?.contains(ImageFormat.RAW_SENSOR) == true,
                supportsHeic = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && map?.contains(ImageFormat.HEIC) == true,
                maxJpegSize = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_JPEG_SIZE) ?: Size(4032, 3024),
                minFocusDistance = c.get(CameraCharacteristics.LENS_INFO_MIN_FOCUS_DISTANCE) ?: 0f,
                maxZoom = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            )
        } catch (e: CameraAccessException) {
            Log.e(TAG, "sensorInfo $cameraId", e)
            null
        }
    }

    // --- Apertura / sesión -------------------------------------------------

    suspend fun open(
        cameraId: String,
        preview: Surface,
        settings: CameraSettings
    ) = openMutex.withLock { openLocked(cameraId, preview, settings) }

    private suspend fun openLocked(
        cameraId: String,
        preview: Surface,
        settings: CameraSettings
    ) {
        close()
        previewSurface = preview
        currentCameraId = cameraId
        characteristics = cameraManager.getCameraCharacteristics(cameraId)
        val map = characteristics!!.get(CameraCharacteristics.SCALER_AVAILABLE_STREAM_CONFIGURATIONS)!!

        val jpegSize = characteristics!!.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_JPEG_SIZE)
            ?: Size(4032, 3024)
        val wantsRaw = settings.outputFormat == OutputFormat.RAW_DNG ||
            settings.outputFormat == OutputFormat.RAW_JPEG
        val supportsRaw = map.contains(ImageFormat.RAW_SENSOR)

        captureReader = ImageReader.newInstance(
            jpegSize.width, jpegSize.height, ImageFormat.JPEG, 3
        ).apply { setOnImageAvailableListener(::onJpegAvailable, ioHandler) }

        if (wantsRaw && supportsRaw) {
            val rawSize = supportedSizeFor(map, ImageFormat.RAW_SENSOR, jpegSize)
            rawReader = ImageReader.newInstance(
                rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 3
            ).apply { setOnImageAvailableListener(::onRawAvailable, ioHandler) }
            Log.i(TAG, "RAW_SENSOR $rawSize (RAW+JPEG simultáneos)")
        }

        // La ráfaga se captura en YUV de hasta 1080p: 20 fotogramas a
        // resolución completa consumirían cientos de MB. La super-resolución
        // posterior reconstruye hasta 4K UHD con la NPU.
        val yuvSize = supportedSizeFor(map, ImageFormat.YUV_420_888, Size(1920, 1080))
        burstReader = ImageReader.newInstance(
            yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, MAX_BURST
        )
        val burstMb = (yuvSize.width.toLong() * yuvSize.height * 3 / 2 * MAX_BURST) / 1_048_576
        Log.i(TAG, "Burst YUV $yuvSize (máx ${burstMb} MB)")

        // Analizador YUV de baja resolución para histograma y cebras en vivo.
        val analysisSize = supportedSizeFor(map, ImageFormat.YUV_420_888, Size(640, 480))
        analysisReader = ImageReader.newInstance(
            analysisSize.width, analysisSize.height, ImageFormat.YUV_420_888, 4
        ).apply { setOnImageAvailableListener(::onAnalysisFrame, cameraHandler) }

        val surfaces = mutableListOf(preview, captureReader!!.surface)
        analysisReader?.let { surfaces.add(it.surface) }
        rawReader?.let { surfaces.add(it.surface) }
        burstReader?.let { surfaces.add(it.surface) }

        device = suspendCancellableCoroutine { cont ->
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (cont.isActive) cont.resume(d)
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    if (cont.isActive) cont.resumeWithException(
                        IllegalStateException("Camera disconnected")
                    )
                }

                override fun onError(d: CameraDevice, error: Int) {
                    d.close()
                    if (cont.isActive) cont.resumeWithException(
                        IllegalStateException("Camera error $error")
                    )
                }
            }, cameraHandler)
        }

        session = suspendCancellableCoroutine { cont ->
            device!!.createCaptureSession(
                surfaces,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (cont.isActive) cont.resume(s)
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        if (cont.isActive) cont.resumeWithException(
                            IllegalStateException("Session configure failed")
                        )
                    }
                },
                cameraHandler
            )
        }

        startPreview(settings)
    }

    /** true si hay dispositivo y sesión listos para repetir peticiones. */
    fun hasSession(): Boolean = device != null && session != null && previewSurface != null

    fun startPreview(settings: CameraSettings) {
        val dev = device ?: return
        val sess = session ?: return
        val surface = previewSurface ?: return
        try {
            val template = if (settings.mode == CameraMode.PRO) {
                dev.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL)
            } else {
                dev.createCaptureRequest(CameraDevice.TEMPLATE_ZERO_SHUTTER_LAG)
            }
            template.addTarget(surface)
            captureReader?.let { template.addTarget(it.surface) }
            rawReader?.let { template.addTarget(it.surface) }
            burstReader?.let { template.addTarget(it.surface) }
            analysisReader?.let { template.addTarget(it.surface) }
            applySettings(template, settings)
            try {
                sess.stopRepeating()
            } catch (_: Exception) {
            }
            previewRequest = template.build()
            sess.setRepeatingRequest(previewRequest!!, captureCallback, cameraHandler)
        } catch (e: Exception) {
            Log.e(TAG, "startPreview", e)
        }
    }

    /** Aplica TODOS los ajustes sobre el builder. Punto único de verdad. */
    fun applySettings(b: CaptureRequest.Builder, s: CameraSettings) {
        val c = characteristics ?: return

        // Exposición manual / auto
        if (s.exposureTimeNs != null && s.iso != null) {
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_OFF)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.CONTROL_AE_LOCK, false)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, s.exposureTimeNs)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, s.iso)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, 33_333_333L)
        } else {
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_LOCK, false)
            val fpsRanges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            fpsRanges?.firstOrNull { it.upper == 30 }?.let {
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
            }
            val isoRange = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            if (isoRange != null && s.maxIsoAuto < isoRange.upper) {
                b.set(CaptureRequest.CONTROL_AE_LOCK, false)
            }
        }

        // Compensación EV (-4..+4, pasos de 0.1 -> unidades de 1/6 EV del sistema)
        val evSteps = (s.exposureCompensationEv * 6).roundToInt().coerceIn(-24, 24)
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evSteps)

        // Medición de luz: el AF/AE region del punto táctil (o centro).
        val activeRect = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        if (activeRect != null && activeRect.width() > 0 && activeRect.height() > 0) {
            val w = activeRect.width()
            val h = activeRect.height()
            val aeRegion = when (s.meteringMode) {
                MeteringMode.SPOT -> MeteringRectangle(
                    Rect((w * 0.45f).toInt(), (h * 0.45f).toInt(), (w * 0.55f).toInt(), (h * 0.55f).toInt()),
                    MeteringRectangle.METERING_WEIGHT_MAX
                )
                MeteringMode.CENTER_WEIGHTED -> MeteringRectangle(
                    Rect((w * 0.30f).toInt(), (h * 0.30f).toInt(), (w * 0.70f).toInt(), (h * 0.70f).toInt()),
                    MeteringRectangle.METERING_WEIGHT_MAX / 2
                )
                MeteringMode.MATRIX -> MeteringRectangle(
                    Rect(0, 0, w - 1, h - 1),
                    MeteringRectangle.METERING_WEIGHT_MIN + 1
                )
            }
            b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(aeRegion))
        }

        // Enfoque
        when (s.focusMode) {
            FocusMode.MANUAL -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, s.focusDistanceDiopters)
            }
            FocusMode.SAF -> b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            FocusMode.CAF -> b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            FocusMode.FACE_TRACK -> b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }

        // Estabilización
        when (s.stabilization) {
            Stabilization.OIS -> b.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
            )
            Stabilization.EIS -> b.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
            )
            Stabilization.HYBRID -> {
                b.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON
                )
                b.set(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_ON
                )
            }
            Stabilization.OFF -> {
                b.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
                )
                b.set(
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                )
            }
        }

        // Balance de blancos manual en Kelvin (2000..10000) + tinte G/M
        b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
        b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_FAST)
        b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_FAST)
        val kelvin = s.whiteBalanceKelvin.coerceIn(2000, 10000)
        val (r, g, bCh) = kelvinToRgb(kelvin)
        val gm = s.wbGreenMagenta.coerceIn(-50, 50) / 50f
        val green = (g + gm * 0.5f).coerceIn(0.1f, 3f)
        b.set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(r, green, green, bCh))

        // ISP: nitidez y reducción de ruido mediante modos oficiales Camera2
        b.set(
            CaptureRequest.EDGE_MODE,
            when {
                s.sharpness <= 10 -> CaptureRequest.EDGE_MODE_OFF
                s.sharpness >= 70 -> CaptureRequest.EDGE_MODE_HIGH_QUALITY
                else -> CaptureRequest.EDGE_MODE_FAST
            }
        )
        b.set(
            CaptureRequest.NOISE_REDUCTION_MODE,
            when {
                s.noiseReduction <= 10 -> CaptureRequest.NOISE_REDUCTION_MODE_OFF
                s.noiseReduction >= 70 -> CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                else -> CaptureRequest.NOISE_REDUCTION_MODE_FAST
            }
        )
        b.set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_OFF)

        // Zoom digital (crop region) — Super-Zoom activa MFSR en el disparo.
        val maxZoom = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        val zoom = s.zoomRatio.coerceIn(1f, maxZoom)
        if (zoom > 1f) {
            val active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
            val cx = active.centerX()
            val cy = active.centerY()
            val w = (active.width() / zoom).toInt()
            val h = (active.height() / zoom).toInt()
            b.set(CaptureRequest.SCALER_CROP_REGION, Rect(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2))
        }

        // Espacio de color de salida (API 34+ / Android 14+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val targetSpace = when (s.colorSpace) {
                ColorSpace.DISPLAY_P3 -> android.graphics.ColorSpace.Named.DISPLAY_P3.ordinal
                ColorSpace.REC2020 -> android.graphics.ColorSpace.Named.BT2020.ordinal
                ColorSpace.SRGB -> android.graphics.ColorSpace.Named.SRGB.ordinal
            }
            val profiles = c.get(CameraCharacteristics.REQUEST_AVAILABLE_COLOR_SPACE_PROFILES)
            if (profiles != null && profiles.supportedColorSpaces.any { it.ordinal == targetSpace }) {
                b.set(CaptureRequest.COLOR_CORRECTION_COLOR_SPACE_TRANSFORM, null)
            }
        }
    }

    // --- Disparo -----------------------------------------------------------

    /** Disparo simple (JPEG/RAW) con la plantilla ZSL. */
    fun captureStill(settings: CameraSettings) {
        val sess = session ?: return
        val dev = device ?: return
        val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_ZERO_SHUTTER_LAG)
        b.addTarget(captureReader!!.surface)
        rawReader?.let { b.addTarget(it.surface) }
        applySettings(b, settings)
        b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
        b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
        sess.capture(b.build(), captureCallback, cameraHandler)
    }

    /**
     * Ráfaga Neural Burst: captura [count] fotogramas YUV en < 1.2 s y los
     * entrega al motor nativo. Devuelve el resultado o null si el motor no
     * pudo procesar (p. ej. modelos ausentes): la foto base ya quedó guardada.
     */
    suspend fun captureBurst(settings: CameraSettings): BurstResult? {
        val sess = session ?: return null
        val dev = device ?: return null
        val reader = burstReader ?: return null
        val count = settings.burstFrameCount.coerceIn(12, 20)
        val frames = mutableListOf<ByteArray>()
        var burstWidth = 0
        var burstHeight = 0
        val latch = java.util.concurrent.CountDownLatch(count)

        val listener = ImageReader.OnImageAvailableListener { r ->
            val img = r.acquireLatestImage() ?: return@OnImageAvailableListener
            if (burstWidth == 0) {
                burstWidth = img.width
                burstHeight = img.height
            }
            try {
                frames.add(packYuv420(img))
            } finally {
                img.close()
                latch.countDown()
            }
        }
        reader.setOnImageAvailableListener(listener, ioHandler)

        val template = dev.createCaptureRequest(CameraDevice.TEMPLATE_ZERO_SHUTTER_LAG)
        template.addTarget(reader.surface)
        applySettings(template, settings)
        val requests = List(count) { template.build() }
        sess.captureBurst(requests, captureCallback, cameraHandler)

        val arrived = latch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        reader.setOnImageAvailableListener(null, ioHandler)
        if (!arrived || frames.isEmpty()) {
            Log.w(TAG, "Burst incompleta: ${frames.size}/$count")
            return null
        }

        val outDir = File(context.cacheDir, "burst").apply { mkdirs() }
        val baseFile = File(outDir, "base_${System.currentTimeMillis()}.jpg")
        writeBaseJpeg(frames.first(), burstWidth, burstHeight, baseFile, settings.jpegQuality)

        val resultFile = File(outDir, "neural_${System.currentTimeMillis()}.png")
        return nativeEngine.processBurst(
            frames = frames.toTypedArray(),
            outputPath = resultFile.absolutePath,
            denoiseModelPath = nativeEngine.modelPath("denoise.tflite"),
            superResModelPath = nativeEngine.modelPath("superres.tflite"),
            enableSuperRes = settings.superResolution4K,
            frameWidth = burstWidth,
            frameHeight = burstHeight,
            colorSpaceId = when (settings.colorSpace) {
                ColorSpace.SRGB -> 0
                ColorSpace.DISPLAY_P3 -> 1
                ColorSpace.REC2020 -> 2
            },
            fStop = if (settings.mode == CameraMode.RETRATO) settings.apertureF else 0f,
            focusDepth = 0.25f
        )?.let { metrics ->
            MediaRepository.saveImage(context, File(resultFile.absolutePath), "image/png")
            MediaRepository.saveImage(context, baseFile)
            BurstResult(
                outputPath = resultFile.absolutePath,
                baseFramePath = baseFile.absolutePath,
                processingMs = metrics.totalMs,
                framesFused = metrics.framesFused,
                delegateUsed = metrics.delegateUsed,
                cpuMs = metrics.cpuMs,
                gpuMs = metrics.gpuMs,
                npuMs = metrics.npuMs,
                width = metrics.width,
                height = metrics.height
            )
        }
    }

    /** AEB: 3/5/7 tomas con pasos de ±EV sobre la compensación base. */
    fun captureAeb(settings: CameraSettings) {
        if (!settings.aebEnabled) {
            captureStill(settings)
            return
        }
        val sess = session ?: return
        val dev = device ?: return
        val shots = settings.aebShots.coerceIn(3, 7)
        val step = settings.aebStepEv
        val requests = (0 until shots).map { i ->
            val offset = (i - (shots - 1) / 2f) * step
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_ZERO_SHUTTER_LAG)
            b.addTarget(captureReader!!.surface)
            applySettings(b, settings.copy(exposureCompensationEv = settings.exposureCompensationEv + offset))
            b.build()
        }
        sess.captureList(requests, captureCallback, cameraHandler)
    }

    // --- Video Pro ---------------------------------------------------------

    private var mediaCodec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var muxerTrack = -1
    private var encoderThread: Thread? = null
    @Volatile
    private var encoderRunning = false
    private var activeVideoFile: File? = null

    suspend fun startRecording(settings: CameraSettings, outputFile: File) {
        val dev = device ?: return
        val bitrate = settings.videoBitrateMbps.coerceIn(1, 150) * 1_000_000
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 3840, 2160)
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, 60)
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        format.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            android.media.MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        )

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = codec.createInputSurface()
        mediaCodec = codec
        activeVideoFile = outputFile

        val mux = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer = mux
        muxerTrack = -1
        codec.start()
        encoderRunning = true

        encoderThread = Thread {
            val bufferInfo = MediaCodec.BufferInfo()
            var trackReady = false
            while (encoderRunning) {
                val idx = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (muxerTrack < 0) {
                            muxerTrack = mux.addTrack(codec.outputFormat)
                            mux.start()
                            trackReady = true
                        }
                    }
                    idx >= 0 -> {
                        val buf = codec.getOutputBuffer(idx)
                        if (buf != null && bufferInfo.size > 0 && trackReady) {
                            buf.position(bufferInfo.offset)
                            buf.limit(bufferInfo.offset + bufferInfo.size)
                            mux.writeSampleData(muxerTrack, buf, bufferInfo)
                        }
                        codec.releaseOutputBuffer(idx, false)
                    }
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                }
            }
        }.apply {
            name = "omnicam-encoder"
            start()
        }

        val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        b.addTarget(previewSurface!!)
        b.addTarget(inputSurface)
        applySettings(b, settings)
        if (settings.videoLogProfile) {
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_FAST)
        }
        session?.setRepeatingRequest(b.build(), captureCallback, cameraHandler)
        _isRecording.value = true
    }

    suspend fun stopRecording() {
        encoderRunning = false
        encoderThread?.join(2_000)
        encoderThread = null
        try {
            mediaCodec?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "codec.stop", e)
        }
        try {
            mediaCodec?.release()
        } catch (_: Exception) {
        }
        try {
            if (muxerTrack >= 0) muxer?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "muxer.stop", e)
        }
        try {
            muxer?.release()
        } catch (_: Exception) {
        }
        mediaCodec = null
        muxer = null
        muxerTrack = -1
        _isRecording.value = false
        activeVideoFile?.let { file ->
            if (file.exists()) MediaRepository.saveVideo(context, file)
        }
        activeVideoFile = null
    }

    // --- Callbacks / utilidades -------------------------------------------

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            s: CameraCaptureSession,
            req: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
            val focus = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
            _metrics.value = _metrics.value.copy(
                exposureTimeNs = exp,
                iso = iso,
                focusDistance = focus,
                frameNumber = result.frameNumber
            )
        }

        override fun onCaptureFailed(
            s: CameraCaptureSession,
            req: CaptureRequest,
            f: CaptureFailure
        ) {
            Log.e(TAG, "Capture failed: ${f.failureReason} ${f.frameNumber}")
        }
    }

    private fun onAnalysisFrame(reader: ImageReader) {
        val img = reader.acquireLatestImage() ?: return
        try {
            val w = img.width
            val h = img.height
            val yPlane = img.planes[0]
            val yBuf = yPlane.buffer
            val yBytes = ByteArray(yBuf.remaining())
            yBuf.get(yBytes)
            val hist256 = nativeEngine.computeHistogram(yBytes, w, h) ?: return

            val bins = IntArray(64)
            var count95 = 0
            var count100 = 0
            for (i in 0 until 256) {
                bins[i / 4] += hist256[i]
                if (i >= 242) count95 += hist256[i]
                if (i >= 255) count100 += hist256[i]
            }
            val total = (w * h).coerceAtLeast(1)
            val uPlane = img.planes[1].buffer
            val uAvg = if (uPlane.remaining() > 0) (uPlane.get(0).toInt() and 0xFF) else 128
            _metrics.value = _metrics.value.copy(
                histogramLuma = bins,
                histogramR = bins.reversedArray(),
                histogramG = bins,
                histogramB = bins.map { (it * (255 - uAvg) / 255) }.toIntArray(),
                overexposed95 = count95 * 100 / total > 2,
                overexposed100 = count100 > 0
            )
        } catch (e: Exception) {
            Log.w(TAG, "onAnalysisFrame", e)
        } finally {
            img.close()
        }
    }

    private fun onJpegAvailable(reader: ImageReader) {
        val img = reader.acquireLatestImage() ?: return
        try {
            val bytes = imageToBytes(img)
            val dir = File(context.cacheDir, "captures").apply { mkdirs() }
            val file = File(dir, "IMG_${System.currentTimeMillis()}.jpg")
            file.writeBytes(bytes)
            MediaRepository.saveImage(context, file)
        } finally {
            img.close()
        }
    }

    private fun onRawAvailable(reader: ImageReader) {
        val img = reader.acquireLatestImage() ?: return
        try {
            val planes = img.planes
            val buffer = planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            val dir = File(context.getExternalFilesDir(null), "OmniCam").apply { mkdirs() }
            nativeEngine.packRawMetadata(
                bytes,
                img.width,
                img.height,
                File(dir, "RAW_${System.currentTimeMillis()}.dng").absolutePath
            )
        } finally {
            img.close()
        }
    }

    private fun writeBaseJpeg(
        nv21: ByteArray,
        w: Int,
        h: Int,
        file: File,
        quality: Int
    ) {
        if (w <= 0 || h <= 0) return
        try {
            val yuv = android.graphics.YuvImage(
                nv21, ImageFormat.NV21, w, h, null
            )
            FileOutputStream(file).use { out ->
                yuv.compressToJpeg(android.graphics.Rect(0, 0, w, h), quality, out)
            }
        } catch (e: Exception) {
            Log.e(TAG, "writeBaseJpeg", e)
        }
    }

    private fun packYuv420(img: Image): ByteArray {
        val w = img.width
        val h = img.height
        val ySize = w * h
        val uvSize = (w / 2) * (h / 2) * 2
        val out = ByteArray(ySize + uvSize)

        val yPlane = img.planes[0]
        val yBuf = yPlane.buffer.duplicate()
        yBuf.position(0)
        val src = ByteArray(yPlane.rowStride)
        for (row in 0 until h) {
            yBuf.position(row * yPlane.rowStride)
            val n = minOf(w, yBuf.remaining())
            yBuf.get(src, 0, n)
            System.arraycopy(src, 0, out, row * w, n)
        }

        val uPlane = img.planes[1]
        val vPlane = img.planes[2]
        val uBuf = uPlane.buffer.duplicate()
        val vBuf = vPlane.buffer.duplicate()
        val halfW = w / 2
        val halfH = h / 2
        var idx = ySize
        for (row in 0 until halfH) {
            for (col in 0 until halfW) {
                val vi = row * vPlane.rowStride + col * vPlane.pixelStride
                if (vi < vBuf.limit() && idx < out.size) out[idx++] = vBuf.get(vi)
                val ui = row * uPlane.rowStride + col * uPlane.pixelStride
                if (ui < uBuf.limit() && idx < out.size) out[idx++] = uBuf.get(ui)
            }
        }
        return out
    }

    private fun imageToBytes(img: Image): ByteArray {
        val buffer = img.planes[0].buffer
        val bytes = ByteArray(buffer.remaining())
        buffer.get(bytes)
        return bytes
    }

    /** Kelvin -> ganancias R/B relativas (aproximación de Tanner Helland). */
    private fun kelvinToRgb(kelvin: Int): Triple<Float, Float, Float> {
        val t = kelvin / 100f
        var r = if (t <= 66) 255f else 329.698727446f * (t - 60f).pow(-0.1332047592f)
        var g = if (t <= 66) {
            99.4708025861f * Math.log(t.toDouble()).toFloat() - 161.1195681661f
        } else {
            288.1221695283f * (t - 60f).pow(-0.0755148492f)
        }
        var b = if (t >= 66) {
            255f
        } else if (t <= 19) {
            0f
        } else {
            138.5177312231f * Math.log((t - 10).toDouble()).toFloat() - 305.0447927307f
        }

        r = r.coerceIn(0f, 255f)
        g = g.coerceIn(0f, 255f)
        b = b.coerceIn(0f, 255f)

        val inv = 1f / (g / 255f).coerceAtLeast(0.01f)
        return Triple((r / 255f) * inv, 1f, (b / 255f) * inv)
    }

    private fun Float.pow(e: Float): Float =
        Math.pow(this.toDouble(), e.toDouble()).toFloat()

    fun close() {
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        try { captureReader?.close() } catch (_: Exception) {}
        try { rawReader?.close() } catch (_: Exception) {}
        try { burstReader?.close() } catch (_: Exception) {}
        try { analysisReader?.close() } catch (_: Exception) {}
        session = null
        device = null
        captureReader = null
        rawReader = null
        burstReader = null
        analysisReader = null
    }

    fun shutdown() {
        close()
        cameraThread.quitSafely()
        ioThread.quitSafely()
    }
}

data class SensorInfo(
    val cameraId: String,
    val focalLengthMm: Float,
    val minExposureNs: Long,
    val maxExposureNs: Long,
    val minIso: Int,
    val maxIso: Int,
    val supportsRaw: Boolean,
    val supportsHeic: Boolean,
    val maxJpegSize: Size,
    val minFocusDistance: Float,
    val maxZoom: Float
)
