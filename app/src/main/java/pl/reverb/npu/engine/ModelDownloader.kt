package pl.reverb.npu.engine

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

data class ModelPaths(
    val tokenizerFile: File,
    val presetVoicePlFile: File,
    val backboneFile: File,
    val codecDecoderFile: File,
    val codecEncoderFile: File
)

class ModelDownloader(private val context: Context) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val modelsDir = File(context.filesDir, "reverb_models").apply { mkdirs() }
    private val assetsCacheDir = File(context.filesDir, "reverb_assets").apply { mkdirs() }

    /** Ustawiane raz po wykryciu sprzętu; wybiera model skompilowany dla konkretnego układu. */
    @Volatile
    var socModel: String = ""

    /** Po błędzie dedykowanego modelu SM8845 przechodzimy na ogólny model V73. */
    @Volatile
    private var useV73Fallback = false

    private val usesSm8845Model: Boolean
        get() = socModel == SOC_SM8845 && !useV73Fallback

    /** Zwraca true, jeśli jest jeszcze zapasowy model NPU do wypróbowania. */
    fun switchToFallbackQnnModel(): Boolean {
        if (!usesSm8845Model) return false
        useV73Fallback = true
        return true
    }

    companion object {
        private const val SOC_SM8845 = "SM8845"
        private const val SM8845_FILE = "reverb_qnn_int8_sm8845.pte"
        private const val GH_RELEASE_SM8845_QNN =
            "https://github.com/malcerz/Reverb/releases/download/v1.0.3/$SM8845_FILE"
        private const val HF_REVERB_BASE =
            "https://huggingface.co/software-mansion/Reverb-TTS/resolve/main"
        private const val HF_CODEC_BASE =
            "https://huggingface.co/software-mansion/higgs-audio-v2-tokenizer-ExecuTorch/resolve/v1.0.0"
        private const val GH_RELEASE_SM8635_QNN =
            "https://github.com/malcerz/Reverb/releases/download/v1.0.3/reverb_qnn_int4_sm8635.pte"

        const val URL_BACKBONE_VULKAN =
            "$HF_REVERB_BASE/model/executorch/vulkan/int4/reverb_vulkan_int4.pte"
        const val URL_DECODER_VULKAN =
            "$HF_CODEC_BASE/decoder/vulkan/fp16/codec_decoder_vulkan_fp16.pte"
        const val URL_ENCODER_VULKAN =
            "$HF_CODEC_BASE/encoder/vulkan/int8/codec_encoder_vulkan_int8.pte"
    }

    private fun genericQnnArch(htpArch: Int): Int =
        if (socModel != SOC_SM8845 && htpArch in listOf(69, 73, 75, 79, 81)) htpArch else 73

    private fun urlBackboneQnn(htpArch: Int, isCutDownVtcm: Boolean): String = when {
        isCutDownVtcm -> GH_RELEASE_SM8635_QNN
        usesSm8845Model -> GH_RELEASE_SM8845_QNN
        else -> "$HF_REVERB_BASE/model/executorch/qnn/int4/reverb_qnn_int4_v${genericQnnArch(htpArch)}.pte"
    }

    fun getBundledTokenizerFile(): File {
        val out = File(assetsCacheDir, "tokenizer.json")
        if (!out.exists() || out.length() < 100_000L) {
            context.assets.open("tokenizer.json").use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
        }
        return out
    }

    fun getBundledPolishVoiceFile(): File {
        val out = File(assetsCacheDir, "pl_male_standard.json")
        if (!out.exists() || out.length() < 100L) {
            context.assets.open("voices/pl_male_standard.json").use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
        }
        return out
    }

    fun getVulkanBackboneFile(): File = File(modelsDir, "reverb_vulkan_int4.pte")
    fun getQnnBackboneFile(htpArch: Int, isCutDownVtcm: Boolean): File {
        if (isCutDownVtcm) {
            return File(modelsDir, "reverb_qnn_int4_sm8635.pte")
        }
        if (usesSm8845Model) {
            return File(modelsDir, SM8845_FILE)
        }
        return File(modelsDir, "reverb_qnn_int4_v${genericQnnArch(htpArch)}.pte")
    }
    fun getCustomSm8635BackboneFile(): File = File(modelsDir, "reverb_qnn_int4_sm8635_custom.pte")
    fun getCodecDecoderFile(): File = File(modelsDir, "codec_decoder_vulkan_fp16.pte")
    fun getCodecEncoderFile(): File = File(modelsDir, "codec_encoder_vulkan_int8.pte")

    fun cleanupObsoleteV73OnCutDownVtcm(isCutDownVtcm: Boolean) {
        if (isCutDownVtcm) {
            val old8MbFile = File(modelsDir, "reverb_qnn_int4_v73.pte")
            if (old8MbFile.exists()) {
                old8MbFile.delete()
            }
        }
    }

    fun areSynthesisModelsPresent(
        mode: AcceleratorMode,
        htpArch: Int,
        isCutDownVtcm: Boolean,
        useCustomSm8635Pte: Boolean
    ): Boolean {
        val backbone = resolveBackboneFile(mode, htpArch, isCutDownVtcm, useCustomSm8635Pte)
        return backbone.exists() && backbone.length() > 10_000_000L &&
            getCodecDecoderFile().exists() && getCodecDecoderFile().length() > 5_000_000L
    }

    fun isVoiceCloningEncoderPresent(): Boolean {
        val enc = getCodecEncoderFile()
        return enc.exists() && enc.length() > 10_000_000L
    }

    fun resolveBackboneFile(
        mode: AcceleratorMode,
        htpArch: Int,
        isCutDownVtcm: Boolean,
        useCustomSm8635Pte: Boolean
    ): File {
        return when (mode) {
            AcceleratorMode.VULKAN_COMPUTE -> getVulkanBackboneFile()
            AcceleratorMode.QNN_HEXAGON_NPU -> {
                if (useCustomSm8635Pte && getCustomSm8635BackboneFile().exists()) {
                    getCustomSm8635BackboneFile()
                } else {
                    getQnnBackboneFile(htpArch, isCutDownVtcm)
                }
            }
        }
    }

    suspend fun importCustomBackbonePte(uri: Uri): File = withContext(Dispatchers.IO) {
        val dest = getCustomSm8635BackboneFile()
        context.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        } ?: throw IllegalArgumentException("Nie można otworzyć wybranego pliku .pte")
        if (dest.length() < 1_000_000L) {
            dest.delete()
            throw IllegalArgumentException("Wybrany plik .pte jest nieprawidłowy lub zbyt mały.")
        }
        dest
    }

    suspend fun ensureModelsDownloaded(
        mode: AcceleratorMode,
        htpArch: Int,
        isCutDownVtcm: Boolean,
        includeVoiceEncoder: Boolean,
        useCustomSm8635Pte: Boolean,
        onProgress: (label: String, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): ModelPaths = withContext(Dispatchers.IO) {
        val tokenizer = getBundledTokenizerFile()
        val presetVoice = getBundledPolishVoiceFile()

        cleanupObsoleteV73OnCutDownVtcm(isCutDownVtcm)

        val backboneFile = resolveBackboneFile(mode, htpArch, isCutDownVtcm, useCustomSm8635Pte)
        if (!backboneFile.exists() || backboneFile.length() < 10_000_000L) {
            val url = when (mode) {
                AcceleratorMode.VULKAN_COMPUTE -> URL_BACKBONE_VULKAN
                AcceleratorMode.QNN_HEXAGON_NPU -> urlBackboneQnn(htpArch, isCutDownVtcm)
            }
            downloadFileResumable(
                url = url,
                targetFile = backboneFile,
                label = "Pobieranie Backbone (${backboneFile.name})",
                onProgress = onProgress
            )
        }

        val decoderFile = getCodecDecoderFile()
        if (!decoderFile.exists() || decoderFile.length() < 5_000_000L) {
            downloadFileResumable(
                url = URL_DECODER_VULKAN,
                targetFile = decoderFile,
                label = "Pobieranie Codec Decoder Vulkan (41 MB)",
                onProgress = onProgress
            )
        }

        val encoderFile = getCodecEncoderFile()
        if (includeVoiceEncoder && (!encoderFile.exists() || encoderFile.length() < 10_000_000L)) {
            downloadFileResumable(
                url = URL_ENCODER_VULKAN,
                targetFile = encoderFile,
                label = "Pobieranie Codec Encoder Vulkan do klonowania głosu (167 MB)",
                onProgress = onProgress
            )
        }

        ModelPaths(
            tokenizerFile = tokenizer,
            presetVoicePlFile = presetVoice,
            backboneFile = backboneFile,
            codecDecoderFile = decoderFile,
            codecEncoderFile = encoderFile
        )
    }

    suspend fun ensureEncoderDownloaded(
        onProgress: (label: String, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val encoderFile = getCodecEncoderFile()
        if (!encoderFile.exists() || encoderFile.length() < 10_000_000L) {
            downloadFileResumable(
                url = URL_ENCODER_VULKAN,
                targetFile = encoderFile,
                label = "Pobieranie Codec Encoder Vulkan do klonowania głosu (167 MB)",
                onProgress = onProgress
            )
        }
        encoderFile
    }

    private suspend fun downloadFileResumable(
        url: String,
        targetFile: File,
        label: String,
        onProgress: (String, Long, Long) -> Unit
    ) {
        val partFile = File(targetFile.parentFile, "${targetFile.name}.part")
        val existingBytes = if (partFile.exists()) partFile.length() else 0L

        val reqBuilder = Request.Builder().url(url)
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        client.newCall(reqBuilder.build()).execute().use { response ->
            if (!response.isSuccessful && response.code != 206) {
                if (response.code == 416) {
                    partFile.delete()
                    return downloadFileResumable(url, targetFile, label, onProgress)
                }
                throw RuntimeException("Błąd pobierania ${targetFile.name}: HTTP ${response.code}")
            }

            val isResume = response.code == 206
            val body = response.body ?: throw RuntimeException("Pusta odpowiedź serwera dla ${targetFile.name}")
            val contentLength = body.contentLength()
            val startOffset = if (isResume) existingBytes else 0L
            val totalBytes = if (contentLength > 0) startOffset + contentLength else -1L

            FileOutputStream(partFile, isResume).use { out ->
                val buffer = ByteArray(64 * 1024)
                var downloaded = startOffset
                var lastReportMs = 0L

                body.byteStream().use { input ->
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        out.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastReportMs >= 120L) {
                            onProgress(label, downloaded, totalBytes)
                            lastReportMs = now
                        }
                    }
                }
                onProgress(label, downloaded, totalBytes)
            }
        }

        if (targetFile.exists()) targetFile.delete()
        if (!partFile.renameTo(targetFile)) {
            partFile.copyTo(targetFile, overwrite = true)
            partFile.delete()
        }
    }
}
