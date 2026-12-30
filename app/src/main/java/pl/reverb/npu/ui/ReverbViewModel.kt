package pl.reverb.npu.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import pl.reverb.npu.engine.AcceleratorMode
import pl.reverb.npu.engine.AudioIo
import pl.reverb.npu.engine.HardwareInfo
import pl.reverb.npu.engine.LoadedPipelineInfo
import pl.reverb.npu.engine.ModelDownloader
import pl.reverb.npu.engine.ReverbTtsEngine
import pl.reverb.npu.engine.ReverbVoiceProfile
import pl.reverb.npu.nativebridge.ReverbNative

data class ReverbUiState(
    val hardware: HardwareInfo? = null,
    val selectedMode: AcceleratorMode = AcceleratorMode.VULKAN_COMPUTE,
    val useCustomSm8635Pte: Boolean = false,
    val hasCustomSm8635Pte: Boolean = false,
    val modelsReadyOnDisk: Boolean = false,
    val encoderReadyOnDisk: Boolean = false,
    val loadedPipeline: LoadedPipelineInfo? = null,
    val isBusy: Boolean = false,
    val busyMessage: String = "",
    val downloadProgress: Float? = null,
    val errorMessage: String? = null,
    val infoBanner: String? = null,

    // Voices
    val voices: List<ReverbVoiceProfile> = emptyList(),
    val selectedVoiceId: String = "pl_male_standard",

    // Synthesis
    val inputText: String = SAMPLE_SENTENCES_PL.first(),
    val speed: Float = 1.0f,
    val diffusionSteps: Int = 6,
    val lastAudio24k: FloatArray? = null,
    val lastAudioDurationSec: Float = 0f,
    val lastNormalizedText: String = "",
    val lastPerfSummary: String = "",
    val isPlaying: Boolean = false,

    // Voice Cloning
    val clonePanelOpen: Boolean = false,
    val cloneVoiceName: String = "Mój głos PL",
    val cloneTranscript: String = DEFAULT_CLONE_PROMPT_PL,
    val recordedSample24k: FloatArray? = null,
    val recordedDurationSec: Float = 0f,
    val isRecording: Boolean = false,
    val micLevelDb: Float = -60f
) {
    val selectedVoice: ReverbVoiceProfile?
        get() = voices.find { it.id == selectedVoiceId } ?: voices.firstOrNull()

    companion object {
        val SAMPLE_SENTENCES_PL = listOf(
            "Cześć! Mówi model Reverb uruchomiony bezpośrednio w telefonie z pełną akceleracją sprzętową, bez udziału procesora CPU.",
            "W 2026 roku synteza mowy i klonowanie głosu po polsku działają w 100% lokalnie na układzie graficznym Vulkan lub NPU.",
            "Chrząszcz brzmi w trzcinie w Szczebrzeszynie, a Reverb generuje naturalną polską intonację w ułamku sekundy."
        )

        const val DEFAULT_CLONE_PROMPT_PL =
            "Dzień dobry, nagrywam krótką próbkę mojego głosu, aby przetestować lokalne klonowanie mowy po polsku w telefonie."
    }
}

class ReverbViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val downloader = ModelDownloader(appContext)
    private val ttsEngine = ReverbTtsEngine(appContext)

    private val _uiState = MutableStateFlow(ReverbUiState())
    val uiState: StateFlow<ReverbUiState> = _uiState.asStateFlow()

    private var activeJob: Job? = null
    private var recordingJob: Job? = null
    private var playbackJob: Job? = null

    init {
        initializeHardwareAndVoices()
    }

    private fun initializeHardwareAndVoices() {
        viewModelScope.launch {
            try {
                ReverbNative.ensureInitialized(appContext)
                val hwJson = ReverbNative.nativeGetHardwareInfoJson()
                val hw = HardwareInfo.fromJson(hwJson)
                downloader.socModel = hw.socModel

                val presetFile = downloader.getBundledPolishVoiceFile()
                downloader.getBundledTokenizerFile()
                val voices = ttsEngine.loadAllVoices(presetFile)
                val recMode = hw.recommendedMode
                val hasCustom = downloader.getCustomSm8635BackboneFile().exists()

                _uiState.update {
                    it.copy(
                        hardware = hw,
                        selectedMode = recMode,
                        hasCustomSm8635Pte = hasCustom,
                        modelsReadyOnDisk = downloader.areSynthesisModelsPresent(
                            recMode,
                            hw.htpArch,
                            hw.isCutDownVtcm,
                            false
                        ),
                        encoderReadyOnDisk = downloader.isVoiceCloningEncoderPresent(),
                        voices = voices,
                        selectedVoiceId = voices.firstOrNull()?.id ?: "pl_male_standard"
                    )
                }
            } catch (e: Throwable) {
                _uiState.update {
                    it.copy(errorMessage = "Błąd inicjalizacji bibliotek natywnych: ${e.message}")
                }
            }
        }
    }

    fun selectMode(mode: AcceleratorMode) {
        val hw = _uiState.value.hardware ?: return
        val useCustom = _uiState.value.useCustomSm8635Pte
        _uiState.update {
            it.copy(
                selectedMode = mode,
                modelsReadyOnDisk = downloader.areSynthesisModelsPresent(
                    mode,
                    hw.htpArch,
                    hw.isCutDownVtcm,
                    useCustom
                ),
                errorMessage = null,
                infoBanner = null
            )
        }
    }

    fun toggleUseCustomSm8635Pte(enabled: Boolean) {
        val hw = _uiState.value.hardware ?: return
        val mode = _uiState.value.selectedMode
        _uiState.update {
            it.copy(
                useCustomSm8635Pte = enabled,
                modelsReadyOnDisk = downloader.areSynthesisModelsPresent(
                    mode,
                    hw.htpArch,
                    hw.isCutDownVtcm,
                    enabled
                ),
                errorMessage = null
            )
        }
    }

    fun importCustomSm8635Pte(uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyMessage = "Kopiowanie własnego modelu NPU .pte...", errorMessage = null) }
            try {
                val file = downloader.importCustomBackbonePte(uri)
                val hw = _uiState.value.hardware
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        hasCustomSm8635Pte = true,
                        useCustomSm8635Pte = true,
                        selectedMode = AcceleratorMode.QNN_HEXAGON_NPU,
                        modelsReadyOnDisk = downloader.areSynthesisModelsPresent(
                            AcceleratorMode.QNN_HEXAGON_NPU,
                            hw?.htpArch ?: 73,
                            hw?.isCutDownVtcm ?: false,
                            true
                        ),
                        infoBanner = "Zaimportowano własny plik NPU: ${file.name} (${file.length() / (1024 * 1024)} MB)"
                    )
                }
            } catch (e: Throwable) {
                _uiState.update {
                    it.copy(isBusy = false, busyMessage = "", errorMessage = e.message)
                }
            }
        }
    }

    /**
     * Uruchamia [block]; jeśli model NPU nie działa na tym układzie, przełącza na zapasowy
     * model V73 i próbuje ponownie. Błędy sieci i własne pliki .pte nie uruchamiają zamiany.
     */
    private suspend fun <T> withQnnFallback(state: ReverbUiState, block: suspend () -> T): T {
        while (true) {
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message.orEmpty()
                val backboneFailed = listOf("QNN NPU", "Backbone", "'prefill'", "HTTP 404").any { it in msg }
                val canSwitch = state.selectedMode == AcceleratorMode.QNN_HEXAGON_NPU &&
                    !state.useCustomSm8635Pte && backboneFailed && downloader.switchToFallbackQnnModel()
                if (!canSwitch) throw e
                _uiState.update {
                    it.copy(
                        loadedPipeline = null,
                        busyMessage = "Model NPU dla tego układu nie zadziałał, próbuję wersji V73...",
                        infoBanner = "Użyto zapasowego modelu NPU V73. Powód: $msg"
                    )
                }
            }
        }
    }

    fun downloadAndInitializeAccelerator(includeEncoder: Boolean = false) {
        if (_uiState.value.isBusy) return
        val state = _uiState.value
        val hw = state.hardware ?: return

        activeJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isBusy = true,
                    busyMessage = "Przygotowywanie modeli akceleratora...",
                    downloadProgress = null,
                    errorMessage = null,
                    infoBanner = null
                )
            }
            try {
                withQnnFallback(state) {
                    val paths = downloader.ensureModelsDownloaded(
                        mode = state.selectedMode,
                        htpArch = hw.htpArch,
                        isCutDownVtcm = hw.isCutDownVtcm,
                        includeVoiceEncoder = includeEncoder,
                        useCustomSm8635Pte = state.useCustomSm8635Pte
                    ) { label, done, total ->
                        val frac = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null
                        val mbDone = done / (1024 * 1024)
                        val mbTotal = if (total > 0L) "${total / (1024 * 1024)} MB" else "?"
                        _uiState.update {
                            it.copy(
                                busyMessage = "$label ($mbDone / $mbTotal)",
                                downloadProgress = frac
                            )
                        }
                    }

                    _uiState.update {
                        it.copy(
                            modelsReadyOnDisk = true,
                            encoderReadyOnDisk = downloader.isVoiceCloningEncoderPresent(),
                            busyMessage = "Inicjalizacja potoku ${state.selectedMode.titlePl}...",
                            downloadProgress = null
                        )
                    }

                    val loaded = ttsEngine.initializeAcceleratorPipeline(state.selectedMode, paths)
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            busyMessage = "",
                            loadedPipeline = loaded,
                            infoBanner = listOfNotNull(it.infoBanner, "Akcelerator gotowy w ${loaded.loadTimeMs} ms (${loaded.backboneBackend} + ${loaded.codecBackend})").joinToString("\n")
                        )
                    }
                }
            } catch (e: Throwable) {
                val msg = e.message ?: "Nieznany błąd inicjalizacji akceleratora."
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        downloadProgress = null,
                        errorMessage = msg
                    )
                }
            }
        }
    }

    fun updateInputText(text: String) {
        _uiState.update { it.copy(inputText = text) }
    }

    fun updateSpeed(speed: Float) {
        _uiState.update { it.copy(speed = speed) }
    }

    fun updateDiffusionSteps(steps: Int) {
        _uiState.update { it.copy(diffusionSteps = steps) }
    }

    fun selectVoice(id: String) {
        _uiState.update { it.copy(selectedVoiceId = id) }
    }

    fun deleteClonedVoice(id: String) {
        ttsEngine.deleteClonedVoice(id)
        val voices = ttsEngine.loadAllVoices(downloader.getBundledPolishVoiceFile())
        _uiState.update {
            it.copy(
                voices = voices,
                selectedVoiceId = if (it.selectedVoiceId == id) "pl_male_standard" else it.selectedVoiceId
            )
        }
    }

    fun synthesizeAndPlayPolish() {
        if (_uiState.value.isBusy) return
        val state = _uiState.value
        val voice = state.selectedVoice ?: return
        val hw = state.hardware ?: return

        activeJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isBusy = true,
                    busyMessage = "Przygotowanie syntezy...",
                    errorMessage = null
                )
            }
            try {
                val result = withQnnFallback(state) {
                    // Auto-download & load if user clicked Synthesize directly
                    if (_uiState.value.loadedPipeline?.mode != state.selectedMode) {
                        val paths = downloader.ensureModelsDownloaded(
                            mode = state.selectedMode,
                            htpArch = hw.htpArch,
                            isCutDownVtcm = hw.isCutDownVtcm,
                            includeVoiceEncoder = false,
                            useCustomSm8635Pte = state.useCustomSm8635Pte
                        ) { label, done, total ->
                            val frac = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null
                            _uiState.update {
                                it.copy(
                                    busyMessage = "$label (${done / (1024 * 1024)} MB)",
                                    downloadProgress = frac
                                )
                            }
                        }
                        _uiState.update {
                            it.copy(
                                modelsReadyOnDisk = true,
                                busyMessage = "Ładowanie modelu na akcelerator...",
                                downloadProgress = null
                            )
                        }
                        val loaded = ttsEngine.initializeAcceleratorPipeline(state.selectedMode, paths)
                        _uiState.update { it.copy(loadedPipeline = loaded) }
                    }

                    ttsEngine.synthesizeSpeech(
                        rawText = state.inputText,
                        voice = voice,
                        language = "pl",
                        speed = state.speed,
                        steps = state.diffusionSteps
                    ) { chunkMsg ->
                        _uiState.update { it.copy(busyMessage = chunkMsg) }
                    }
                }

                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        lastAudio24k = result.audio24k,
                        lastAudioDurationSec = result.durationSec,
                        lastNormalizedText = result.normalizedText,
                        lastPerfSummary = result.perfSummary
                    )
                }
                playGeneratedAudio()
            } catch (e: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        downloadProgress = null,
                        errorMessage = e.message ?: "Błąd syntezy mowy."
                    )
                }
            }
        }
    }

    fun playGeneratedAudio() {
        val audio = _uiState.value.lastAudio24k ?: return
        playbackJob?.cancel()
        playbackJob = viewModelScope.launch {
            _uiState.update { it.copy(isPlaying = true) }
            try {
                AudioIo.playPcm24k(audio)
            } finally {
                _uiState.update { it.copy(isPlaying = false) }
            }
        }
    }

    fun playRecordedReferenceSample() {
        val audio = _uiState.value.recordedSample24k ?: return
        playbackJob?.cancel()
        playbackJob = viewModelScope.launch {
            _uiState.update { it.copy(isPlaying = true) }
            try {
                AudioIo.playPcm24k(audio)
            } finally {
                _uiState.update { it.copy(isPlaying = false) }
            }
        }
    }

    fun stopAudio() {
        AudioIo.stopPlayback()
        playbackJob?.cancel()
        _uiState.update { it.copy(isPlaying = false) }
    }

    fun toggleClonePanel() {
        _uiState.update { it.copy(clonePanelOpen = !it.clonePanelOpen, errorMessage = null) }
    }

    fun updateCloneVoiceName(name: String) {
        _uiState.update { it.copy(cloneVoiceName = name) }
    }

    fun updateCloneTranscript(transcript: String) {
        _uiState.update { it.copy(cloneTranscript = transcript) }
    }

    fun startVoiceRecording() {
        if (_uiState.value.isRecording || _uiState.value.isBusy) return
        stopAudio()
        recordingJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isRecording = true,
                    recordedDurationSec = 0f,
                    micLevelDb = -60f,
                    errorMessage = null
                )
            }
            try {
                val samples = AudioIo.recordMicrophone24k(maxDurationSec = 15) { sec, db ->
                    _uiState.update { it.copy(recordedDurationSec = sec, micLevelDb = db) }
                }
                _uiState.update {
                    it.copy(
                        isRecording = false,
                        micLevelDb = -60f,
                        recordedSample24k = samples,
                        recordedDurationSec = samples.size / 24000f
                    )
                }
            } catch (e: Throwable) {
                _uiState.update {
                    it.copy(
                        isRecording = false,
                        micLevelDb = -60f,
                        errorMessage = e.message
                    )
                }
            }
        }
    }

    fun stopVoiceRecording() {
        AudioIo.stopRecordingSignal()
    }

    fun importReferenceAudioUri(uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true, busyMessage = "Dekodowanie i resampling pliku audio do 24 kHz...", errorMessage = null) }
            try {
                val audio24k = AudioIo.decodeAudioUriTo24kMono(appContext, uri)
                val clipped = if (audio24k.size > 24000 * 20) audio24k.copyOfRange(0, 24000 * 20) else audio24k
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        recordedSample24k = clipped,
                        recordedDurationSec = clipped.size / 24000f,
                        infoBanner = "Wczytano próbkę audio (${"%.1f".format(clipped.size / 24000f)} s, 24 kHz mono)."
                    )
                }
            } catch (e: Throwable) {
                _uiState.update {
                    it.copy(isBusy = false, busyMessage = "", errorMessage = e.message)
                }
            }
        }
    }

    fun cloneVoiceNow() {
        if (_uiState.value.isBusy) return
        val state = _uiState.value
        val sample = state.recordedSample24k ?: run {
            _uiState.update { it.copy(errorMessage = "Najpierw nagraj swój głos (3–15 s) lub wczytaj plik WAV.") }
            return
        }
        val hw = state.hardware ?: return

        activeJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isBusy = true,
                    busyMessage = "Sprawdzanie modelu Codec Encoder Vulkan...",
                    errorMessage = null
                )
            }
            try {
                withQnnFallback(state) {
                    // Ensure main pipeline + Vulkan voice encoder are downloaded and initialized
                    val paths = downloader.ensureModelsDownloaded(
                        mode = state.selectedMode,
                        htpArch = hw.htpArch,
                        isCutDownVtcm = hw.isCutDownVtcm,
                        includeVoiceEncoder = true,
                        useCustomSm8635Pte = state.useCustomSm8635Pte
                    ) { label, done, total ->
                        val frac = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null
                        _uiState.update {
                            it.copy(
                                busyMessage = "$label (${done / (1024 * 1024)} MB)",
                                downloadProgress = frac
                            )
                        }
                    }

                    if (_uiState.value.loadedPipeline?.mode != state.selectedMode) {
                        _uiState.update {
                            it.copy(busyMessage = "Inicjalizacja akceleratora...", downloadProgress = null)
                        }
                        val loaded = ttsEngine.initializeAcceleratorPipeline(state.selectedMode, paths)
                        _uiState.update { it.copy(loadedPipeline = loaded) }
                    }
                }

                _uiState.update {
                    it.copy(
                        encoderReadyOnDisk = true,
                        busyMessage = "Klonowanie głosu na GPU Vulkan Compute (Higgs Audio v2 INT8)...",
                        downloadProgress = null
                    )
                }

                val newVoice = ttsEngine.cloneVoiceOnAccelerator(
                    voiceName = state.cloneVoiceName,
                    audio24k = sample,
                    rawTranscript = state.cloneTranscript,
                    language = "pl"
                )
                val updatedVoices = ttsEngine.loadAllVoices(downloader.getBundledPolishVoiceFile())

                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        voices = updatedVoices,
                        selectedVoiceId = newVoice.id,
                        clonePanelOpen = false,
                        infoBanner = "Sklonowano głos '${newVoice.displayName}' (${newVoice.totalFrames} ramek RVQ na Vulkan Compute)!"
                    )
                }
            } catch (e: Throwable) {
                _uiState.update {
                    it.copy(
                        isBusy = false,
                        busyMessage = "",
                        downloadProgress = null,
                        errorMessage = e.message ?: "Błąd podczas klonowania głosu."
                    )
                }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        AudioIo.stopRecordingSignal()
        AudioIo.stopPlayback()
    }
}
