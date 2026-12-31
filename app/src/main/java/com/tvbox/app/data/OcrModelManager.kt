package com.tvbox.app.data

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import com.tvbox.app.domain.OCR_MODEL_VERSION
import com.tvbox.app.domain.OcrModelPack
import com.tvbox.app.domain.OcrModelState
import com.tvbox.app.domain.selectOcrModelPack
import dalvik.system.DexClassLoader
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** One OCR text line from the downloaded engine; coordinates are pixels. */
internal data class OcrLine(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/**
 * Downloads, verifies and loads the on-demand OCR model pack.
 *
 * The pack zip contains a plugin dex (Tesseract wrapper), the native
 * libraries for the device ABI and the language data. It is loaded with a
 * [DexClassLoader] whose library search path points at the downloaded
 * libs, so the plugin's System.loadLibrary calls resolve there. The dex
 * file is made read-only after install (required for dynamic code loading
 * on Android 14+). Nothing is uploaded; OCR runs fully on-device.
 */
internal object OcrModelManager {
    private val _state = MutableStateFlow<OcrModelState>(OcrModelState.NotDownloaded)
    val state: StateFlow<OcrModelState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var downloadJob: Job? = null
    @Volatile private var engine: Any? = null
    @Volatile private var recognizeMethod: java.lang.reflect.Method? = null

    val pack: OcrModelPack? =
        selectOcrModelPack(Build.SUPPORTED_ABIS?.toList().orEmpty())

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private fun installDir(context: Context): File =
        File(context.filesDir, "ocr-model/${pack?.abi ?: "unsupported"}")

    /** Reflect the already-downloaded state; call before showing smart UI. */
    fun refresh(context: Context) {
        if (pack == null) {
            _state.value = OcrModelState.Unsupported
            return
        }
        if (_state.value is OcrModelState.Downloading ||
            _state.value == OcrModelState.Verifying
        ) return
        _state.value = if (isInstalled(context)) {
            OcrModelState.Ready
        } else {
            OcrModelState.NotDownloaded
        }
    }

    private fun isInstalled(context: Context): Boolean {
        val dir = installDir(context)
        val marker = File(dir, ".installed")
        if (!marker.isFile) return false
        val expected = "$OCR_MODEL_VERSION:${pack?.sha256}"
        if (runCatching { marker.readText().trim() }.getOrNull() != expected) return false
        return File(dir, "plugin.dex").isFile &&
            File(dir, "tessdata/chi_sim.traineddata").isFile &&
            File(dir, "tessdata/eng.traineddata").isFile &&
            File(dir, "lib/${pack?.abi}").listFiles()?.any { it.name.endsWith(".so") } == true
    }

    /** Start (or retry) the model download; no-op when ready/downloading. */
    fun ensureDownloaded(context: Context) {
        val appContext = context.applicationContext
        if (pack == null) {
            _state.value = OcrModelState.Unsupported
            return
        }
        if (isInstalled(appContext)) {
            _state.value = OcrModelState.Ready
            return
        }
        if (downloadJob?.isActive == true) return
        downloadJob = scope.launch {
            runCatching { downloadAndInstall(appContext) }
                .onSuccess { _state.value = OcrModelState.Ready }
                .onFailure { error ->
                    if (error is kotlinx.coroutines.CancellationException) {
                        _state.value = OcrModelState.NotDownloaded
                    } else {
                        _state.value = OcrModelState.Failed(
                            error.message ?: "下载失败",
                        )
                    }
                }
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
    }

    private fun downloadAndInstall(context: Context) {
        val pack = requireNotNull(pack)
        val dir = installDir(context)
        val staging = File(context.filesDir, "ocr-model-staging")
        staging.deleteRecursively()
        staging.mkdirs()
        val zipFile = File(staging, pack.fileName)
        var lastError: Exception? = null
        // GitHub release asset; retry the whole download on reset/timeout.
        for (attempt in 1..3) {
            try {
                download(pack.downloadUrl, zipFile)
                lastError = null
                break
            } catch (error: Exception) {
                lastError = error
                zipFile.delete()
            }
        }
        if (lastError != null) throw lastError
        _state.value = OcrModelState.Verifying
        val actualSha = sha256(zipFile)
        require(actualSha.equals(pack.sha256, ignoreCase = true)) {
            "模型包校验失败"
        }
        val extracted = File(staging, "extracted")
        extracted.mkdirs()
        unzip(zipFile, extracted)
        // Sanity-check the layout before swapping it in.
        require(File(extracted, "plugin.dex").isFile) { "模型包损坏" }
        require(File(extracted, "tessdata/chi_sim.traineddata").isFile) { "模型包损坏" }
        require(
            File(extracted, "lib/${pack.abi}").listFiles()
                ?.any { it.name.endsWith(".so") } == true,
        ) { "模型包损坏" }
        File(extracted, ".installed")
            .writeText("$OCR_MODEL_VERSION:${pack.sha256}")
        // Dynamic dex loading on Android 14+ requires a read-only dex file.
        File(extracted, "plugin.dex").setReadOnly()
        closeEngine()
        dir.parentFile?.mkdirs()
        dir.deleteRecursively()
        check(extracted.renameTo(dir)) { "模型安装失败" }
        staging.deleteRecursively()
    }

    private fun download(url: String, target: File) {
        _state.value = OcrModelState.Downloading(0)
        val request = Request.Builder().url(url).build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "下载失败（${response.code}）" }
            val body = requireNotNull(response.body)
            val total = body.contentLength()
            var copied = 0L
            body.byteStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (total > 0) {
                            _state.value = OcrModelState.Downloading(
                                (copied * 100 / total).toInt().coerceIn(0, 100),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun unzip(zipFile: File, targetDir: File) {
        ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val outFile = File(targetDir, entry.name)
                // Zip-slip guard: entries must stay inside the target dir.
                require(
                    outFile.canonicalPath.startsWith(targetDir.canonicalPath + File.separator),
                ) { "模型包损坏" }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    outFile.outputStream().use { zip.copyTo(it) }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Load (once) and return the OCR engine, or null when the model is not
     * downloaded / fails to load. Engine API is reflective: the plugin dex
     * provides com.tvbox.ocrplugin.TesseractOcrEngine(String dataPath) with
     * recognize(Bitmap): List<String[]> and close().
     */
    @Synchronized
    fun engineOrNull(context: Context): ((Bitmap) -> List<OcrLine>)? {
        val pack = pack ?: return null
        if (!isInstalled(context)) return null
        if (engine == null) {
            runCatching {
                val dir = installDir(context)
                // Preload in dependency order so the plugin's loadLibrary
                // calls and inter-library DT_NEEDED entries resolve.
                val libDir = File(dir, "lib/${pack.abi}")
                listOf("libjpeg.so", "libpngx.so", "libleptonica.so", "libtesseract.so")
                    .forEach { name ->
                        runCatching { System.load(File(libDir, name).absolutePath) }
                    }
                val loader = DexClassLoader(
                    File(dir, "plugin.dex").absolutePath,
                    null,
                    File(dir, "lib/${pack.abi}").absolutePath,
                    javaClass.classLoader,
                )
                val clazz = loader.loadClass("com.tvbox.ocrplugin.TesseractOcrEngine")
                engine = clazz.getConstructor(String::class.java)
                    .newInstance(dir.absolutePath)
                recognizeMethod = clazz.getMethod("recognize", Bitmap::class.java)
            }.onFailure {
                engine = null
                recognizeMethod = null
                // Corrupt install: force a re-download next time smart opens.
                File(installDir(context), ".installed").delete()
                _state.value = OcrModelState.Failed("模型损坏，点击重试")
                return null
            }
        }
        val instance = engine ?: return null
        val method = recognizeMethod ?: return null
        return { bitmap ->
            @Suppress("UNCHECKED_CAST")
            val rows = method.invoke(instance, bitmap) as? List<Array<String>>
                ?: emptyList()
            rows.mapNotNull { row ->
                if (row.size < 5) return@mapNotNull null
                OcrLine(
                    text = row[0],
                    left = row[1].toIntOrNull() ?: 0,
                    top = row[2].toIntOrNull() ?: 0,
                    right = row[3].toIntOrNull() ?: 0,
                    bottom = row[4].toIntOrNull() ?: 0,
                )
            }
        }
    }

    @Synchronized
    private fun closeEngine() {
        runCatching {
            engine?.javaClass?.getMethod("close")?.invoke(engine)
        }
        engine = null
        recognizeMethod = null
    }
}
