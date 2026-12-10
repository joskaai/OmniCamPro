package com.omnicam.pro.native

import android.content.Context
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.nnapi.NnApiDelegate
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * Puente JNI al motor nativo (C++20 / Vulkan / GLES compute) + inferencia
 * LiteRT acelerada por NNAPI (APU MediaTek).
 *
 * - [nativeProcessBurst]: alineación y fusión MFSR/HDR + escalado en C++.
 * - [denoise]/[superResolve]: Interpreter LiteRT real con delegado NNAPI,
 *   que en Dimensity enruta a la APU cuando el fabricante lo expone.
 */
class NativeEngine(private val context: Context? = null) {

    var available: Boolean = false
        private set

    private var denoiseInterpreter: Interpreter? = null
    private var superResInterpreter: Interpreter? = null
    private var nnApiDelegate: NnApiDelegate? = null
    var activeDelegate: String = "CPU"
        private set

    init {
        available = try {
            System.loadLibrary("omnicam_native")
            true
        } catch (e: UnsatisfiedLinkError) {
            android.util.Log.e("OmniCam/Native", "No se pudo cargar omnicam_native", e)
            false
        }
    }

    data class NativeBurstMetrics(
        val totalMs: Long,
        val cpuMs: Long,
        val gpuMs: Long,
        val npuMs: Long,
        val framesFused: Int,
        val delegateUsed: String,
        val width: Int,
        val height: Int
    )

    // --- Modelos ----------------------------------------------------------

    /**
     * Carga un modelo desde assets. Devuelve null si el archivo no existe:
     * el pipeline lo trata como "sin NPU disponible" y no bloquea la captura.
     */
    private fun loadModel(assetName: String): MappedByteBuffer? {
        val ctx = context ?: return null
        return try {
            val dest = File(ctx.filesDir, "models/$assetName")
            if (!dest.exists()) {
                ctx.assets.open("models/$assetName").use { input ->
                    dest.parentFile?.mkdirs()
                    FileOutputStream(dest).use { out -> input.copyTo(out) }
                }
            }
            FileChannel.open(dest.toPath()).map(
                FileChannel.MapMode.READ_ONLY, 0, dest.length()
            )
        } catch (e: Exception) {
            android.util.Log.w("OmniCam/Inference",
                "Modelo $assetName no disponible (${e.message}); se omite la etapa NPU")
            null
        }
    }

    private fun createNnApiDelegate(): NnApiDelegate? = try {
        NnApiDelegate(NnApiDelegate.Options().apply {
            setUseNnapiCpu(true)
            setAllowFp16(true)
        })
    } catch (e: Exception) {
        android.util.Log.w("OmniCam/Inference", "NNAPI no disponible", e)
        null
    }

    private fun interpreterFor(assetName: String): Interpreter? {
        val model = loadModel(assetName) ?: return null
        return try {
            val delegate = nnApiDelegate ?: createNnApiDelegate().also { nnApiDelegate = it }
            val opts = Interpreter.Options().apply {
                setNumThreads(Runtime.getRuntime().availableProcessors().coerceAtLeast(2))
                delegate?.let { addDelegate(it) }
                setUseXNNPACK(true)
            }
            Interpreter(model, opts).also {
                activeDelegate = if (delegate != null) "NNAPI" else "XNNPACK/CPU"
            }
        } catch (e: Exception) {
            android.util.Log.e("OmniCam/Inference", "Fallo creando $assetName", e)
            null
        }
    }

    // --- Pipeline público ------------------------------------------------

    fun processBurst(
        frames: Array<ByteArray>,
        outputPath: String,
        denoiseModelPath: String,
        superResModelPath: String,
        enableSuperRes: Boolean,
        frameWidth: Int,
        frameHeight: Int,
        colorSpaceId: Int,
        fStop: Float = 0f,
        focusDepth: Float = 0.25f
    ): NativeBurstMetrics? {
        if (!available) return null
        val nativeMetrics = try {
            nativeProcessBurst(frames, outputPath, denoiseModelPath, superResModelPath,
                enableSuperRes, frameWidth, frameHeight, colorSpaceId, fStop, focusDepth)
        } catch (e: Exception) {
            android.util.Log.e("OmniCam/Native", "processBurst", e)
            null
        } ?: return null

        // Etapa NPU real: si hay modelos, se ejecutan sobre la salida nativa.
        val npuStart = System.nanoTime()
        denoise(outputPath)
        if (enableSuperRes) superResolve(outputPath)
        val npuMs = (System.nanoTime() - npuStart) / 1_000_000

        return nativeMetrics.copy(
            npuMs = npuMs,
            totalMs = nativeMetrics.cpuMs + nativeMetrics.gpuMs + npuMs,
            delegateUsed = if (activeDelegate == "CPU") nativeMetrics.delegateUsed
            else activeDelegate
        )
    }

    /** Denoising con modelo .tflite (NHWC float32, mismo tamaño entrada/salida). */
    fun denoise(imagePath: String): Boolean {
        val interp = denoiseInterpreter ?: interpreterFor("denoise.tflite")
            ?.also { denoiseInterpreter = it } ?: return false
        return runImageModel(interp, imagePath)
    }

    /** Super-resolución x4 (o x2) con modelo .tflite; salida hasta 4K UHD. */
    fun superResolve(imagePath: String): Boolean {
        val interp = superResInterpreter ?: interpreterFor("superres.tflite")
            ?.also { superResInterpreter = it } ?: return false
        return runImageModel(interp, imagePath)
    }

    private fun runImageModel(interp: Interpreter, imagePath: String): Boolean {
        return try {
            val inputShape = interp.getInputTensor(0).shape()          // [1,H,W,3]
            val inH = inputShape[1]; val inW = inputShape[2]
            val outShape = interp.getOutputTensor(0).shape()
            val outH = outShape[1]; val outW = outShape[2]

            val src = android.graphics.BitmapFactory.decodeFile(imagePath) ?: return false
            val scaled = android.graphics.Bitmap.createScaledBitmap(src, inW, inH, true)

            val inBuf = ByteBuffer.allocateDirect(4 * inW * inH * 3)
                .order(ByteOrder.nativeOrder())
            val pixels = IntArray(inW * inH)
            scaled.getPixels(pixels, 0, inW, 0, 0, inW, inH)
            for (p in pixels) {
                inBuf.putFloat(((p shr 16) and 0xFF) / 255f)
                inBuf.putFloat(((p shr 8) and 0xFF) / 255f)
                inBuf.putFloat((p and 0xFF) / 255f)
            }
            inBuf.rewind()

            val outBuf = ByteBuffer.allocateDirect(4 * outW * outH * 3)
                .order(ByteOrder.nativeOrder())
            interp.run(inBuf, outBuf)
            outBuf.rewind()

            val outPixels = IntArray(outW * outH)
            for (i in outPixels.indices) {
                val r = (outBuf.float * 255f).toInt().coerceIn(0, 255)
                val g = (outBuf.float * 255f).toInt().coerceIn(0, 255)
                val b = (outBuf.float * 255f).toInt().coerceIn(0, 255)
                outPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            val outBmp = android.graphics.Bitmap.createBitmap(
                outPixels, outW, outH, android.graphics.Bitmap.Config.ARGB_8888
            )
            FileOutputStream(imagePath).use { out ->
                outBmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            }
            !src.isRecycled
        } catch (e: Exception) {
            android.util.Log.e("OmniCam/Inference", "runImageModel", e)
            false
        }
    }

    // --- RAW / análisis ---------------------------------------------------

    private fun assetModelPathIfExists(name: String): String {
        val ctx = context ?: return ""
        val dest = File(ctx.filesDir, "models/$name")
        if (dest.exists()) return dest.absolutePath
        return try {
            ctx.assets.open("models/$name").use { input ->
                dest.parentFile?.mkdirs()
                FileOutputStream(dest).use { out -> input.copyTo(out) }
            }
            dest.absolutePath
        } catch (_: Exception) { "" }
    }

    fun modelPath(name: String): String = assetModelPathIfExists(name)

    fun packRawMetadata(rawBuffer: ByteArray, width: Int, height: Int, dngPath: String): Boolean {
        if (!available) return false
        return try { nativePackRawMetadata(rawBuffer, width, height, dngPath) }
        catch (_: Exception) { false }
    }

    fun computeHistogram(yuvBuffer: ByteArray, width: Int, height: Int): IntArray? {
        if (!available) return null
        return try { nativeComputeHistogram(yuvBuffer, width, height) } catch (_: Exception) { null }
    }

    fun focusPeakingScore(yuvBuffer: ByteArray, width: Int, height: Int): Float {
        if (!available) return 0f
        return try { nativeFocusPeakingScore(yuvBuffer, width, height) } catch (_: Exception) { 0f }
    }

    fun close() {
        try { denoiseInterpreter?.close() } catch (_: Exception) {}
        try { superResInterpreter?.close() } catch (_: Exception) {}
        try { nnApiDelegate?.close() } catch (_: Exception) {}
        denoiseInterpreter = null; superResInterpreter = null; nnApiDelegate = null
    }

    private external fun nativeProcessBurst(
        frames: Array<ByteArray>,
        outputPath: String,
        denoiseModelPath: String,
        superResModelPath: String,
        enableSuperRes: Boolean,
        frameWidth: Int,
        frameHeight: Int,
        colorSpaceId: Int,
        fStop: Float,
        focusDepth: Float
    ): NativeBurstMetrics?

    private external fun nativePackRawMetadata(
        rawBuffer: ByteArray, width: Int, height: Int, dngPath: String
    ): Boolean

    private external fun nativeComputeHistogram(
        yuvBuffer: ByteArray, width: Int, height: Int
    ): IntArray?

    private external fun nativeFocusPeakingScore(
        yuvBuffer: ByteArray, width: Int, height: Int
    ): Float
}
