package com.example.translation

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import com.example.remote.EclipseRemoteManager
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

data class EsrganModelState(
    val isDownloaded: Boolean = false,
    val isDownloading: Boolean = false,
    val progressPercent: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val modelSizeBytes: Long = 0L,
    val errorMessage: String? = null
)

/**
 * On-Device Neural AI Super-Resolution using Microsoft ONNX Runtime (`realesr-general-x4v3.onnx`, ~5 MB).
 *
 * - Controlled remotely via Eclipse Core (`realesrgan_ai_upscaler_enabled` & `esrgan_onnx_url`).
 * - Downloads over Wi-Fi OR 4G/5G Mobile Data into app-private `filesDir/models/realesrgan.onnx`.
 * - Runs OOM-safe overlapping tiled inference (`TILE_SIZE = 192`, `OVERLAP = 12`, 4x output)
 *   closing every `OnnxTensor` and `OrtSession.Result` immediately per tile.
 */
object RealEsrganUpscaler {

    private const val DEFAULT_MODEL_URL =
        "https://huggingface.co/Heliosoph/realesrgan-onnx/resolve/main/realesr-general-x4v3.onnx"

    private const val MODELS_SUBDIR = "models"
    private const val MODEL_FILENAME = "realesrgan.onnx"
    private const val MODEL_TEMP_FILENAME = "realesrgan.onnx.tmp"
    private const val MIN_VALID_MODEL_BYTES = 1_000_000L

    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 45_000
    private const val MAX_REDIRECTS = 8

    private const val SCALE = 4
    private const val TILE_SIZE = 192
    private const val OVERLAP = 12
    private const val INTRA_OP_THREADS = 4

    private val downloadInFlight = AtomicBoolean(false)
    private val sessionLock = Any()

    private var ortEnv: OrtEnvironment? = null
    private var ortSession: OrtSession? = null
    private var loadedModelPath: String? = null

    private val _modelState = MutableStateFlow(EsrganModelState())
    val modelState: StateFlow<EsrganModelState> = _modelState.asStateFlow()

    fun isRemotelyEnabled(): Boolean {
        return EclipseRemoteManager.isFeatureEnabled("realesrgan_ai_upscaler_enabled", true)
    }

    fun getModelUrl(): String {
        val raw = EclipseRemoteManager.getVar("esrgan_onnx_url", DEFAULT_MODEL_URL).trim()
        return if (raw.startsWith("https://", ignoreCase = true)) raw else DEFAULT_MODEL_URL
    }

    fun getModelFile(context: Context): File {
        val modelsDir = File(context.applicationContext.filesDir, MODELS_SUBDIR)
        return File(modelsDir, MODEL_FILENAME)
    }

    fun isModelDownloaded(context: Context): Boolean {
        val file = getModelFile(context)
        return file.exists() && file.isFile && file.length() >= MIN_VALID_MODEL_BYTES
    }

    fun refreshModelStatus(context: Context) {
        val file = getModelFile(context)
        val ready = file.exists() && file.isFile && file.length() >= MIN_VALID_MODEL_BYTES
        _modelState.update {
            it.copy(
                isDownloaded = ready,
                modelSizeBytes = if (ready) file.length() else 0L,
                errorMessage = if (ready) null else it.errorMessage
            )
        }
    }

    /**
     * Downloads the ~5 MB Real-ESRGAN 4x `.onnx` model on demand over Wi-Fi or 4G/5G Mobile Data,
     * following redirects cleanly into `filesDir/models/realesrgan.onnx.tmp` then renaming atomically.
     */
    suspend fun downloadModel(context: Context): Result<File> = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!downloadInFlight.compareAndSet(false, true)) {
            return@withContext Result.failure(IllegalStateException("Model download already in progress."))
        }

        val modelsDir = File(appContext.filesDir, MODELS_SUBDIR).apply { mkdirs() }
        val tempFile = File(modelsDir, MODEL_TEMP_FILENAME)
        val finalFile = File(modelsDir, MODEL_FILENAME)
        val initialUrl = getModelUrl()

        _modelState.update {
            it.copy(
                isDownloading = true,
                progressPercent = 0,
                downloadedBytes = 0L,
                totalBytes = 0L,
                errorMessage = null
            )
        }

        var connection: HttpURLConnection? = null
        try {
            var currentUrl = initialUrl
            var redirects = 0

            while (true) {
                ensureActive()
                if (!currentUrl.startsWith("https://", ignoreCase = true)) {
                    throw IllegalStateException("Only secure HTTPS model URLs are allowed.")
                }
                connection?.disconnect()
                connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    useCaches = false
                    setRequestProperty("Accept", "application/octet-stream, */*")
                    setRequestProperty("User-Agent", "Kana-Android")
                }

                val code = connection.responseCode
                if (code in listOf(
                        HttpURLConnection.HTTP_MOVED_PERM,
                        HttpURLConnection.HTTP_MOVED_TEMP,
                        HttpURLConnection.HTTP_SEE_OTHER,
                        307,
                        308
                    )
                ) {
                    val location = connection.getHeaderField("Location")
                        ?: throw IllegalStateException("Model server returned an empty redirect.")
                    redirects++
                    if (redirects > MAX_REDIRECTS) {
                        throw IllegalStateException("Too many redirects while downloading AI model.")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    continue
                }

                if (code !in 200..299) {
                    throw IllegalStateException("Model download failed (HTTP $code).")
                }
                break
            }

            val conn = connection ?: throw IllegalStateException("Connection unavailable.")
            val totalBytes = conn.contentLengthLong.coerceAtLeast(-1L)
            var downloaded = 0L
            var lastReportedBytes = -1L

            if (tempFile.exists()) tempFile.delete()

            BufferedInputStream(conn.inputStream, 32 * 1024).use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read

                        if (downloaded - lastReportedBytes >= 48 * 1024 ||
                            (totalBytes > 0 && downloaded >= totalBytes)
                        ) {
                            lastReportedBytes = downloaded
                            val pct = if (totalBytes > 0) {
                                ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            } else {
                                ((downloaded * 100L) / (5_200_000L)).toInt().coerceIn(0, 99)
                            }
                            _modelState.update {
                                it.copy(
                                    isDownloading = true,
                                    progressPercent = pct,
                                    downloadedBytes = downloaded,
                                    totalBytes = if (totalBytes > 0) totalBytes else 0L
                                )
                            }
                        }
                    }
                    output.flush()
                }
            }

            if (!tempFile.exists() || tempFile.length() < MIN_VALID_MODEL_BYTES) {
                tempFile.delete()
                throw IllegalStateException("Downloaded AI model file was incomplete. Please retry.")
            }

            // Close any previously loaded session before replacing model file
            synchronized(sessionLock) {
                closeSessionLocked()
            }

            if (finalFile.exists()) finalFile.delete()
            if (!tempFile.renameTo(finalFile)) {
                tempFile.copyTo(finalFile, overwrite = true)
                tempFile.delete()
            }

            _modelState.update {
                EsrganModelState(
                    isDownloaded = true,
                    isDownloading = false,
                    progressPercent = 100,
                    downloadedBytes = finalFile.length(),
                    totalBytes = finalFile.length(),
                    modelSizeBytes = finalFile.length(),
                    errorMessage = null
                )
            }
            Result.success(finalFile)
        } catch (e: CancellationException) {
            tempFile.delete()
            _modelState.update {
                it.copy(
                    isDownloading = false,
                    progressPercent = 0,
                    errorMessage = "Download canceled."
                )
            }
            throw e
        } catch (e: Exception) {
            tempFile.delete()
            val message = e.localizedMessage ?: "Unable to download Real-ESRGAN AI model."
            _modelState.update {
                it.copy(
                    isDownloaded = isModelDownloaded(appContext),
                    isDownloading = false,
                    progressPercent = 0,
                    errorMessage = message
                )
            }
            Result.failure(e)
        } finally {
            connection?.disconnect()
            downloadInFlight.set(false)
        }
    }

    /**
     * Runs OOM-safe overlapping tiled Real-ESRGAN 4x neural inference on [source].
     *
     * Does NOT recycle [source]; returns a brand-new ARGB_8888 4x stitched Bitmap (clamped so
     * output dimensions never exceed [maxSafeDim]), or `null` if the model is unavailable or fails
     * so callers can fall back gracefully with zero crashes.
     */
    fun upscale4xTiled(
        context: Context,
        source: Bitmap,
        maxSafeDim: Int,
        isCancelled: () -> Boolean = { false }
    ): Bitmap? {
        if (!isRemotelyEnabled() || !isModelDownloaded(context)) {
            return null
        }

        val pair = getOrCreateSession(context) ?: return null
        val (env, session) = pair
        val inputName = session.inputNames.firstOrNull() ?: return null

        val safeMaxOut = maxSafeDim.coerceIn(1600, 4096)
        val maxInputSide = (safeMaxOut / SCALE).coerceAtLeast(256)

        val srcW = source.width.coerceAtLeast(1)
        val srcH = source.height.coerceAtLeast(1)
        val srcMaxSide = max(srcW, srcH)

        // Pre-fit oversized inputs so the 4x stitched canvas ALWAYS stays <= maxSafeDim (zero OOM!)
        var workingInput: Bitmap = source
        var ownsWorkingInput = false
        var outBitmap: Bitmap? = null

        return try {
            if (srcMaxSide > maxInputSide) {
                val fitScale = maxInputSide.toFloat() / srcMaxSide.toFloat()
                val fitW = (srcW * fitScale).roundToInt().coerceAtLeast(16)
                val fitH = (srcH * fitScale).roundToInt().coerceAtLeast(16)
                workingInput = createFilteredBitmap(source, fitW, fitH)
                ownsWorkingInput = true
            }

            val inW = workingInput.width
            val inH = workingInput.height
            val outW = inW * SCALE
            val outH = inH * SCALE

            val targetBitmap = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            outBitmap = targetBitmap

            val maxTileSide = TILE_SIZE + OVERLAP * 2
            val reusableFloatArray = FloatArray(3 * maxTileSide * maxTileSide)
            val reusableInputPixels = IntArray(maxTileSide * maxTileSide)
            val reusableOutputPixels = IntArray((TILE_SIZE * SCALE) * (TILE_SIZE * SCALE))

            var tileY = 0
            while (tileY < inH) {
                val innerTop = tileY
                val innerBottom = min(tileY + TILE_SIZE, inH)
                val padTop = max(0, innerTop - OVERLAP)
                val padBottom = min(inH, innerBottom + OVERLAP)
                val tileH = padBottom - padTop

                var tileX = 0
                while (tileX < inW) {
                    if (isCancelled()) {
                        targetBitmap.recycle()
                        outBitmap = null
                        return null
                    }

                    val innerLeft = tileX
                    val innerRight = min(tileX + TILE_SIZE, inW)
                    val padLeft = max(0, innerLeft - OVERLAP)
                    val padRight = min(inW, innerRight + OVERLAP)
                    val tileW = padRight - padLeft

                    val planeSize = tileW * tileH
                    workingInput.getPixels(
                        reusableInputPixels,
                        0,
                        tileW,
                        padLeft,
                        padTop,
                        tileW,
                        tileH
                    )

                    // Convert ARGB -> NCHW Float [1, 3, tileH, tileW] normalized to 0f..1f (RGB order)
                    val inv255 = 1f / 255f
                    val gOffset = planeSize
                    val bOffset = planeSize * 2
                    for (i in 0 until planeSize) {
                        val px = reusableInputPixels[i]
                        reusableFloatArray[i] = ((px ushr 16) and 0xFF) * inv255
                        reusableFloatArray[gOffset + i] = ((px ushr 8) and 0xFF) * inv255
                        reusableFloatArray[bOffset + i] = (px and 0xFF) * inv255
                    }

                    val inputBuffer = FloatBuffer.wrap(reusableFloatArray, 0, planeSize * 3)
                    val inputShape = longArrayOf(1L, 3L, tileH.toLong(), tileW.toLong())

                    OnnxTensor.createTensor(env, inputBuffer, inputShape).use { inputTensor ->
                        session.run(mapOf(inputName to inputTensor)).use { result ->
                            val outTensor = result[0] as? OnnxTensor
                                ?: throw IllegalStateException("Unexpected ONNX output tensor type.")
                            val outBuf = outTensor.floatBuffer
                            val outTileW = tileW * SCALE
                            val outTileH = tileH * SCALE
                            val outPlaneSize = outTileW * outTileH

                            // Crop non-overlapping inner region (eliminating tile border seams)
                            val cropLeft = (innerLeft - padLeft) * SCALE
                            val cropTop = (innerTop - padTop) * SCALE
                            val cropW = (innerRight - innerLeft) * SCALE
                            val cropH = (innerBottom - innerTop) * SCALE

                            var dstIdx = 0
                            val gOutOffset = outPlaneSize
                            val bOutOffset = outPlaneSize * 2
                            for (ry in 0 until cropH) {
                                val srcRowBase = (cropTop + ry) * outTileW + cropLeft
                                for (rx in 0 until cropW) {
                                    val idx = srcRowBase + rx
                                    val rf = outBuf.get(idx)
                                    val gf = outBuf.get(gOutOffset + idx)
                                    val bf = outBuf.get(bOutOffset + idx)

                                    val r = (rf.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                                    val g = (gf.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                                    val b = (bf.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                                    reusableOutputPixels[dstIdx++] =
                                        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                                }
                            }

                            targetBitmap.setPixels(
                                reusableOutputPixels,
                                0,
                                cropW,
                                innerLeft * SCALE,
                                innerTop * SCALE,
                                cropW,
                                cropH
                            )
                        }
                    }

                    tileX += TILE_SIZE
                }
                tileY += TILE_SIZE
            }

            val completed = outBitmap
            outBitmap = null
            completed
        } catch (_: OutOfMemoryError) {
            System.gc()
            null
        } catch (_: Throwable) {
            null
        } finally {
            if (ownsWorkingInput && !workingInput.isRecycled) {
                workingInput.recycle()
            }
            if (outBitmap != null && !outBitmap.isRecycled) {
                outBitmap.recycle()
            }
        }
    }

    fun releaseSession() {
        synchronized(sessionLock) {
            closeSessionLocked()
        }
    }

    private fun getOrCreateSession(context: Context): Pair<OrtEnvironment, OrtSession>? {
        synchronized(sessionLock) {
            val modelFile = getModelFile(context)
            if (!isModelDownloaded(context)) return null

            val existingEnv = ortEnv
            val existingSession = ortSession
            if (existingEnv != null &&
                existingSession != null &&
                loadedModelPath == modelFile.absolutePath
            ) {
                return existingEnv to existingSession
            }

            closeSessionLocked()
            return try {
                val env = OrtEnvironment.getEnvironment()
                val sessionOptions = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(INTRA_OP_THREADS)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                val session = env.createSession(modelFile.absolutePath, sessionOptions)
                ortEnv = env
                ortSession = session
                loadedModelPath = modelFile.absolutePath
                env to session
            } catch (_: Throwable) {
                closeSessionLocked()
                null
            }
        }
    }

    private fun closeSessionLocked() {
        runCatching { ortSession?.close() }
        ortSession = null
        loadedModelPath = null
    }

    private fun createFilteredBitmap(src: Bitmap, dstW: Int, dstH: Int): Bitmap {
        val out = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        canvas.drawBitmap(src, Rect(0, 0, src.width, src.height), Rect(0, 0, dstW, dstH), paint)
        return out
    }
}
