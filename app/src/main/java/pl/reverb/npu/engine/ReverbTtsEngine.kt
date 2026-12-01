package pl.reverb.npu.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import pl.reverb.npu.nativebridge.ReverbNative
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.random.Random

data class ReverbVoiceProfile(
    val id: String,
    val displayName: String,
    val language: String,
    val transcript: String,
    val codes: LongArray,
    val speechFrames: Int?,
    val isCloned: Boolean
) {
    val totalFrames: Int get() = codes.size / ReverbTextUtils.CODEBOOKS
    val durationSec: Float get() = totalFrames / ReverbTextUtils.REVERB_FRAME_RATE.toFloat()
}

data class LoadedPipelineInfo(
    val mode: AcceleratorMode,
    val backboneBackend: String,
    val codecBackend: String,
    val isQnnBucketed: Boolean,
    val maxPromptTokens: Int,
    val maxReferenceFrames: Int,
    val maxTargetFrames: Int,
    val loadTimeMs: Long
)

data class SynthesisResult(
    val audio24k: FloatArray,
    val durationSec: Float,
    val normalizedText: String,
    val perfSummary: String,
    val wavFile: File
)

class ReverbTtsEngine(private val context: Context) {

    private val clonedVoicesDir = File(context.filesDir, "cloned_voices").apply { mkdirs() }
    private val outputsDir = File(context.filesDir, "generated_wavs").apply { mkdirs() }

    private var pipelineInfo: LoadedPipelineInfo? = null

    fun getLoadedPipelineInfo(): LoadedPipelineInfo? = pipelineInfo

    fun loadAllVoices(presetPlFile: File): List<ReverbVoiceProfile> {
        val list = mutableListOf<ReverbVoiceProfile>()
        if (presetPlFile.exists()) {
            list.add(
                parseVoiceJson(
                    file = presetPlFile,
                    id = "pl_male_standard",
                    defaultDisplayName = "Polski lektor (wbudowany preset)",
                    isCloned = false
                )
            )
        }
        clonedVoicesDir.listFiles()
            ?.filter { it.extension == "json" }
            ?.sortedByDescending { it.lastModified() }
            ?.forEach { f ->
                runCatching {
                    list.add(
                        parseVoiceJson(
                            file = f,
                            id = f.nameWithoutExtension,
                            defaultDisplayName = f.nameWithoutExtension,
                            isCloned = true
                        )
                    )
                }
            }
        return list
    }

    fun deleteClonedVoice(id: String) {
        File(clonedVoicesDir, "$id.json").delete()
    }

    private fun parseVoiceJson(
        file: File,
        id: String,
        defaultDisplayName: String,
        isCloned: Boolean
    ): ReverbVoiceProfile {
        val obj = JSONObject(file.readText(Charsets.UTF_8))
        val codesArr = obj.getJSONArray("codes")
        val codes = LongArray(codesArr.length()) { idx -> codesArr.getLong(idx) }
        val speechFrames = if (obj.has("speech_frames") && !obj.isNull("speech_frames")) {
            obj.getInt("speech_frames")
        } else {
            null
        }
        return ReverbVoiceProfile(
            id = id,
            displayName = obj.optString("display_name").ifBlank { defaultDisplayName },
            language = obj.optString("language", "pl"),
            transcript = obj.getString("transcript"),
            codes = codes,
            speechFrames = speechFrames,
            isCloned = isCloned
        )
    }

    suspend fun initializeAcceleratorPipeline(
        mode: AcceleratorMode,
        paths: ModelPaths
    ): LoadedPipelineInfo = withContext(Dispatchers.Default) {
        ReverbNative.ensureInitialized(context)
        ReverbNative.nativeLoadTokenizer(paths.tokenizerFile.absolutePath)

        val metaJson = ReverbNative.nativeLoadPipeline(
            backbonePath = paths.backboneFile.absolutePath,
            decoderPath = paths.codecDecoderFile.absolutePath,
            encoderPath = paths.codecEncoderFile.absolutePath
        )
        val obj = JSONObject(metaJson)
        LoadedPipelineInfo(
            mode = mode,
            backboneBackend = obj.getString("backboneBackend"),
            codecBackend = obj.getString("codecBackend"),
            isQnnBucketed = obj.getBoolean("isQnnBucketed"),
            maxPromptTokens = obj.getInt("maxPromptTokens"),
            maxReferenceFrames = obj.getInt("maxReferenceFrames"),
            maxTargetFrames = obj.getInt("maxTargetFrames"),
            loadTimeMs = obj.getLong("loadTimeMs")
        ).also { pipelineInfo = it }
    }

    suspend fun synthesizeSpeech(
        rawText: String,
        voice: ReverbVoiceProfile,
        language: String = "pl",
        speed: Float = 1.0f,
        steps: Int = 6,
        remaskRatio: Float = 0.25f,
        onChunkStatus: (String) -> Unit
    ): SynthesisResult = withContext(Dispatchers.Default) {
        val info = pipelineInfo
            ?: throw IllegalStateException("Najpierw zainicjalizuj akcelerator Vulkan Compute lub QNN NPU.")

        val cleanInput = rawText.trim()
        require(cleanInput.isNotEmpty()) { "Wpisz tekst do syntezy." }

        val normalizedText = ReverbNative.nativeVerbalize(cleanInput, language)

        // Trim reference frames to QNN prefix window if needed (e.g. if QNN half < reference length)
        val effectiveVoice = trimVoiceFramesIfNeeded(voice, info.maxReferenceFrames)
        val refFrames = effectiveVoice.totalFrames
        val paceFrames = min(effectiveVoice.speechFrames ?: refFrames, refFrames)

        fun encodePrompt(chunk: String): IntArray {
            val prompt = ReverbTextUtils.buildPrompt(language, effectiveVoice.transcript, chunk)
            return ReverbNative.nativeEncodePrompt(prompt)
        }

        fun estFrames(chunk: String): Double {
            return ReverbTextUtils.estimateTargetFrames(chunk, effectiveVoice.transcript, paceFrames) / speed
        }

        val maxDurationSec = min(20.0, info.maxTargetFrames.toDouble() / ReverbTextUtils.REVERB_FRAME_RATE)
        val chunks = ReverbTextUtils.partitionReverbText(
            text = normalizedText,
            maxDurationSec = maxDurationSec,
            durationSecFn = { chunk -> estFrames(chunk) / ReverbTextUtils.REVERB_FRAME_RATE },
            fitsFn = { chunk -> encodePrompt(chunk).size <= info.maxPromptTokens }
        )

        val baseSeed = Random.nextInt()
        val renderedChunks = mutableListOf<FloatArray>()
        var totalSamples = 0
        val perfSummaries = mutableListOf<String>()

        for ((idx, chunk) in chunks.withIndex()) {
            coroutineContext.ensureActive()
            onChunkStatus("Synteza na akceleratorze (${idx + 1}/${chunks.size})...")

            val promptIds = encodePrompt(chunk)
            val targetFrames = ReverbTextUtils.roundHalfEven(estFrames(chunk))
                .coerceIn(10, info.maxTargetFrames)

            val rawAudio = ReverbNative.nativeSynthesizeChunk(
                promptIds = promptIds,
                refCodes = effectiveVoice.codes,
                targetFrames = targetFrames,
                steps = steps,
                remaskRatio = remaskRatio,
                seed = baseSeed + idx
            )
            perfSummaries.add(ReverbNative.nativeGetLastPerfSummary())

            // Post-process: cut trailing 0.2s codec tail, trim edge silence, add punctuation pause
            val endCutSamples = floor(0.2 * ReverbTextUtils.REVERB_SAMPLE_RATE).toInt()
            val cutEnd = max(0, rawAudio.size - endCutSamples)
            val trimmed = ReverbTextUtils.trimSilence(
                audio = rawAudio,
                endIdx = cutEnd,
                sampleRate = ReverbTextUtils.REVERB_SAMPLE_RATE,
                thresholdDb = -50.0,
                keepSec = 0.1
            )
            val pauseSamples = (ReverbTextUtils.pauseAfterSec(chunk) * ReverbTextUtils.REVERB_SAMPLE_RATE).roundToInt()
            val withPause = FloatArray(trimmed.size + pauseSamples)
            System.arraycopy(trimmed, 0, withPause, 0, trimmed.size)

            renderedChunks.add(withPause)
            totalSamples += withPause.size
        }

        val merged = FloatArray(totalSamples)
        var pos = 0
        for (part in renderedChunks) {
            System.arraycopy(part, 0, merged, pos, part.size)
            pos += part.size
        }

        val outWav = File(outputsDir, "reverb_last_output.wav")
        AudioIo.saveWav24k(outWav, merged)

        SynthesisResult(
            audio24k = merged,
            durationSec = merged.size.toFloat() / ReverbTextUtils.REVERB_SAMPLE_RATE,
            normalizedText = normalizedText,
            perfSummary = perfSummaries.lastOrNull().orEmpty(),
            wavFile = outWav
        )
    }

    private fun trimVoiceFramesIfNeeded(voice: ReverbVoiceProfile, maxRefFrames: Int): ReverbVoiceProfile {
        val curFrames = voice.totalFrames
        if (curFrames <= maxRefFrames) return voice
        val trimmedCodes = LongArray(ReverbTextUtils.CODEBOOKS * maxRefFrames)
        for (c in 0 until ReverbTextUtils.CODEBOOKS) {
            for (r in 0 until maxRefFrames) {
                trimmedCodes[c * maxRefFrames + r] = voice.codes[c * curFrames + r]
            }
        }
        return voice.copy(
            codes = trimmedCodes,
            speechFrames = voice.speechFrames?.let { min(it, maxRefFrames) }
        )
    }

    /**
     * Zero-shot voice cloning on hardware accelerator (`codec_encoder_vulkan_int8.pte` on Vulkan GPU).
     */
    suspend fun cloneVoiceOnAccelerator(
        voiceName: String,
        audio24k: FloatArray,
        rawTranscript: String,
        language: String = "pl"
    ): ReverbVoiceProfile = withContext(Dispatchers.Default) {
        val cleanTranscript = rawTranscript.trim()
        require(cleanTranscript.isNotEmpty()) {
            "Wpisz dokładną transkrypcję nagranej próbki głosu."
        }

        val minSamples = ReverbTextUtils.REVERB_SAMPLE_RATE * 1 // 1 s
        val maxSamples = ReverbTextUtils.REVERB_SAMPLE_RATE * 20 // 20 s
        require(audio24k.size >= minSamples) {
            "Próbka głosu jest za krótka (${"%.1f".format(audio24k.size / 24000f)} s). Nagraj minimum 3 sekundy mowy."
        }
        val clipped = if (audio24k.size > maxSamples) {
            audio24k.copyOfRange(0, maxSamples)
        } else {
            audio24k
        }

        val verbalizedTranscript = ReverbNative.nativeVerbalize(cleanTranscript, language)
        val speechFrames = ReverbTextUtils.roundHalfEven(
            ReverbTextUtils.speechLengthSec(clipped, ReverbTextUtils.REVERB_SAMPLE_RATE) *
                ReverbTextUtils.REVERB_FRAME_RATE
        ).coerceAtLeast(1)

        val codes = ReverbNative.nativeEncodeVoice(clipped)

        val id = "cloned_${System.currentTimeMillis()}"
        val display = voiceName.trim().ifBlank { "Sklonowany głos (${language.uppercase()})" }

        val json = JSONObject().apply {
            put("display_name", display)
            put("language", language)
            put("transcript", verbalizedTranscript)
            put("speech_frames", speechFrames)
            put("codes", JSONArray().apply {
                for (c in codes) put(c)
            })
        }
        val outFile = File(clonedVoicesDir, "$id.json")
        outFile.writeText(json.toString(), Charsets.UTF_8)

        ReverbVoiceProfile(
            id = id,
            displayName = display,
            language = language,
            transcript = verbalizedTranscript,
            codes = codes,
            speechFrames = speechFrames,
            isCloned = true
        )
    }
}
