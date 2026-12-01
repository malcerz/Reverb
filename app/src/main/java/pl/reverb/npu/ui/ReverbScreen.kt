package pl.reverb.npu.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import pl.reverb.npu.engine.AcceleratorMode
import pl.reverb.npu.engine.HardwareInfo
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ReverbScreen(viewModel: ReverbViewModel) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            viewModel.startVoiceRecording()
        }
    }

    val audioFilePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            viewModel.importReferenceAudioUri(uri)
        }
    }

    val customPtePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            viewModel.importCustomSm8635Pte(uri)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "Reverb-TTS Accelerator (PL)",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "Vulkan Compute & Qualcomm QNN NPU · 0% CPU",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Hardware & Backend Card
            HardwareAcceleratorCard(
                hw = state.hardware,
                selectedMode = state.selectedMode,
                loadedBackendInfo = state.loadedPipeline?.let { "${it.backboneBackend} + ${it.codecBackend}" },
                modelsReadyOnDisk = state.modelsReadyOnDisk,
                useCustomSm8635Pte = state.useCustomSm8635Pte,
                hasCustomSm8635Pte = state.hasCustomSm8635Pte,
                isBusy = state.isBusy,
                onSelectMode = viewModel::selectMode,
                onToggleCustomSm8635 = viewModel::toggleUseCustomSm8635Pte,
                onPickCustomPte = { customPtePicker.launch("*/*") },
                onInitializeClick = { viewModel.downloadAndInitializeAccelerator(includeEncoder = false) }
            )

            // Status / Error / Progress Banners
            if (state.isBusy) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.5.dp
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = state.busyMessage,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        state.downloadProgress?.let { prog ->
                            Spacer(Modifier.height(10.dp))
                            LinearProgressIndicator(
                                progress = { prog },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                }
            }

            state.errorMessage?.let { err ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error
                        )
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            if (state.selectedMode == AcceleratorMode.QNN_HEXAGON_NPU) {
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton(
                                    onClick = { viewModel.selectMode(AcceleratorMode.VULKAN_COMPUTE) }
                                ) {
                                    Text("Przełącz na Vulkan Compute (GPU)")
                                }
                            }
                        }
                    }
                }
            }

            state.infoBanner?.let { info ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = info,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }

            // 2. Voice Selection & Zero-Shot Voice Cloning Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.RecordVoiceOver,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "Głos i klonowanie (Zero-Shot)",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        OutlinedButton(
                            onClick = viewModel::toggleClonePanel,
                            enabled = !state.isBusy
                        ) {
                            Text(if (state.clonePanelOpen) "Zamknij klonowanie" else "+ Sklonuj głos")
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    // Voice horizontal list
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        state.voices.forEach { voice ->
                            val selected = voice.id == state.selectedVoiceId
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = if (selected) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                                border = if (selected) {
                                    BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
                                } else null,
                                modifier = Modifier
                                    .width(190.dp)
                                    .clickable { viewModel.selectVoice(voice.id) }
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = voice.displayName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            modifier = Modifier.weight(1f)
                                        )
                                        if (voice.isCloned) {
                                            IconButton(
                                                onClick = { viewModel.deleteClonedVoice(voice.id) },
                                                modifier = Modifier.size(24.dp)
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Delete,
                                                    contentDescription = "Usuń",
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = "${voice.language.uppercase()} · ${"%.1f".format(voice.durationSec)} s (${voice.totalFrames} ramek)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }

                    state.selectedVoice?.let { v ->
                        Spacer(Modifier.height(10.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Text(
                                    text = "Transkrypcja referencyjna wybranego głosu:",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "„${v.transcript}”",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontStyle = FontStyle.Italic
                                )
                            }
                        }
                    }

                    // Expandable Voice Cloning Studio
                    if (state.clonePanelOpen) {
                        Spacer(Modifier.height(14.dp))
                        HorizontalDivider()
                        Spacer(Modifier.height(14.dp))

                        Text(
                            text = "Studio klonowania głosu (Higgs Audio v2 INT8 — Vulkan Compute)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Nagraj od 3 do 12 sekund czystej mowy po polsku w cichym otoczeniu lub wczytaj plik WAV/M4A, a następnie podaj dokładny tekst wypowiedzi.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(Modifier.height(12.dp))
                        OutlinedTextField(
                            value = state.cloneVoiceName,
                            onValueChange = viewModel::updateCloneVoiceName,
                            label = { Text("Nazwa sklonowanego głosu") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Tekst do przeczytania / transkrypcja:",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            AssistChip(
                                onClick = {
                                    viewModel.updateCloneTranscript(ReverbUiState.DEFAULT_CLONE_PROMPT_PL)
                                },
                                label = { Text("Wstaw tekst PL") }
                            )
                        }

                        OutlinedTextField(
                            value = state.cloneTranscript,
                            onValueChange = viewModel::updateCloneTranscript,
                            minLines = 2,
                            maxLines = 4,
                            modifier = Modifier.fillMaxWidth()
                        )

                        Spacer(Modifier.height(12.dp))

                        // Recorder & WAV Import Controls
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Button(
                                onClick = {
                                    if (state.isRecording) {
                                        viewModel.stopVoiceRecording()
                                    } else {
                                        val hasPerm = ContextCompat.checkSelfPermission(
                                            context,
                                            Manifest.permission.RECORD_AUDIO
                                        ) == PackageManager.PERMISSION_GRANTED
                                        if (hasPerm) {
                                            viewModel.startVoiceRecording()
                                        } else {
                                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (state.isRecording) {
                                        Color(0xFFD32F2F)
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    }
                                ),
                                enabled = !state.isBusy
                            ) {
                                Icon(
                                    imageVector = if (state.isRecording) Icons.Default.Stop else Icons.Default.Mic,
                                    contentDescription = null
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(if (state.isRecording) "Zatrzymaj (${"%.1f".format(state.recordedDurationSec)}s)" else "Nagraj 24 kHz")
                            }

                            OutlinedButton(
                                onClick = { audioFilePicker.launch("audio/*") },
                                enabled = !state.isRecording && !state.isBusy
                            ) {
                                Icon(Icons.Default.FolderOpen, contentDescription = null)
                                Spacer(Modifier.width(6.dp))
                                Text("Plik WAV/Audio")
                            }
                        }

                        if (state.isRecording) {
                            Spacer(Modifier.height(8.dp))
                            val normLevel = ((state.micLevelDb + 60f) / 60f).coerceIn(0f, 1f)
                            LinearProgressIndicator(
                                progress = { normLevel },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(8.dp)
                                    .clip(RoundedCornerShape(4.dp))
                            )
                        }

                        if (state.recordedSample24k != null && !state.isRecording) {
                            Spacer(Modifier.height(10.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "Gotowa próbka: ${"%.2f".format(state.recordedDurationSec)} s (24 kHz mono)",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold
                                )
                                OutlinedButton(onClick = viewModel::playRecordedReferenceSample) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null)
                                    Spacer(Modifier.width(4.dp))
                                    Text("Odsłuchaj próbkę")
                                }
                            }
                        }

                        Spacer(Modifier.height(12.dp))
                        Button(
                            onClick = viewModel::cloneVoiceNow,
                            enabled = !state.isBusy && !state.isRecording && state.recordedSample24k != null,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.GraphicEq, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                if (state.encoderReadyOnDisk) {
                                    "Zakoduj i sklonuj głos na akceleratorze"
                                } else {
                                    "Pobierz Encoder (167 MB) i sklonuj głos"
                                }
                            )
                        }
                    }
                }
            }

            // 3. Polish Test Speech Synthesis Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "Synteza mowy po polsku (Verbalis C++ + Reverb INT4)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(8.dp))

                    Text(
                        text = "Szybkie polskie zdania testowe:",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(6.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        ReverbUiState.SAMPLE_SENTENCES_PL.forEachIndexed { index, sample ->
                            AssistChip(
                                onClick = { viewModel.updateInputText(sample) },
                                label = { Text("Zdanie testowe #${index + 1}") }
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = state.inputText,
                        onValueChange = viewModel::updateInputText,
                        label = { Text("Tekst po polsku do wypowiedzenia") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(Modifier.height(12.dp))

                    // Speed & Diffusion steps controls
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Tempo mowy: ${"%.2f".format(state.speed)}x",
                            style = MaterialTheme.typography.labelMedium
                        )
                        Text(
                            text = "Kroki dyfuzji: ${state.diffusionSteps} (+2 polish)",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                    Slider(
                        value = state.speed,
                        onValueChange = { viewModel.updateSpeed((it * 20f).roundToInt() / 20f) },
                        valueRange = 0.7f..1.4f
                    )

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Kroki:", style = MaterialTheme.typography.labelMedium)
                        listOf(4, 6, 8, 12).forEach { st ->
                            FilterChip(
                                selected = state.diffusionSteps == st,
                                onClick = { viewModel.updateDiffusionSteps(st) },
                                label = { Text(if (st == 6) "6 (domyślnie)" else "$st") }
                            )
                        }
                    }

                    Spacer(Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = viewModel::synthesizeAndPlayPolish,
                            enabled = !state.isBusy && !state.isRecording,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (state.modelsReadyOnDisk) {
                                    "Generuj i odtwórz po polsku"
                                } else {
                                    "Pobierz model (~263 MB) i odtwórz"
                                }
                            )
                        }

                        if (state.isPlaying) {
                            OutlinedButton(onClick = viewModel::stopAudio) {
                                Icon(Icons.Default.Stop, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Stop")
                            }
                        } else if (state.lastAudio24k != null) {
                            OutlinedButton(onClick = viewModel::playGeneratedAudio) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("Powtórz")
                            }
                        }
                    }

                    if (state.lastPerfSummary.isNotBlank()) {
                        Spacer(Modifier.height(12.dp))
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Text(
                                    text = "Wygenerowano ${"%.2f".format(state.lastAudioDurationSec)} s audio (24 kHz)",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = state.lastPerfSummary,
                                    style = MaterialTheme.typography.labelSmall
                                )
                                if (state.lastNormalizedText.isNotBlank()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = "Po normalizacji Verbalis PL: „${state.lastNormalizedText}”",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontStyle = FontStyle.Italic
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HardwareAcceleratorCard(
    hw: HardwareInfo?,
    selectedMode: AcceleratorMode,
    loadedBackendInfo: String?,
    modelsReadyOnDisk: Boolean,
    useCustomSm8635Pte: Boolean,
    hasCustomSm8635Pte: Boolean,
    isBusy: Boolean,
    onSelectMode: (AcceleratorMode) -> Unit,
    onToggleCustomSm8635: (Boolean) -> Unit,
    onPickCustomPte: () -> Unit,
    onInitializeClick: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Memory,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Układ SoC i Akceleracja Sprzętowa",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
            }

            Spacer(Modifier.height(8.dp))

            if (hw != null) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = "Urządzenie: ${hw.deviceModel} · SoC: ${hw.socMarketingName}",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "GPU Vulkan: ${if (hw.vulkanAvailable) "${hw.vulkanGpuName} (Vulkan ${hw.vulkanApiVersion})" else "Brak"}",
                            style = MaterialTheme.typography.labelSmall
                        )
                        Text(
                            text = "Zarejestrowane backendy: ${hw.registeredBackends.joinToString(", ")} · CPU XNNPACK: WYŁĄCZONY (0%)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (loadedBackendInfo != null) {
                            Text(
                                text = "Aktywny potok w pamięci: $loadedBackendInfo",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }
                }

                if (hw.isSnapdragon8sGen3Or7PlusGen3) {
                    Spacer(Modifier.height(8.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "Wykryto ${hw.socModel} (Snapdragon 8s Gen 3 / 7+ Gen 3): układ NPU to Hexagon V73 z okrojoną pamięcią 4 MB VTCM (zamiast 8 MB w 8 Gen 2). Domyślnie aktywny jest szybki Vulkan Compute na GPU (${hw.vulkanGpuName}). Aby użyć okrojonego NPU 4 MB VTCM, wybierz poniżej QNN i załaduj plik skompilowany skryptem export_reverb_sm8635_npu.py.",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))

            AcceleratorMode.entries.forEach { mode ->
                val enabledOption = when (mode) {
                    AcceleratorMode.VULKAN_COMPUTE -> hw?.vulkanAvailable != false
                    AcceleratorMode.QNN_HEXAGON_NPU -> hw?.canAttemptQnn == true
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = enabledOption && !isBusy) { onSelectMode(mode) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    RadioButton(
                        selected = selectedMode == mode,
                        onClick = { onSelectMode(mode) },
                        enabled = enabledOption && !isBusy
                    )
                    Column(modifier = Modifier.padding(start = 4.dp, top = 8.dp)) {
                        Text(
                            text = mode.titlePl,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (enabledOption) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                            }
                        )
                        Text(
                            text = mode.subtitlePl,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Extra SM8635 / custom QNN .pte controls when QNN is selected
            if (selectedMode == AcceleratorMode.QNN_HEXAGON_NPU) {
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = useCustomSm8635Pte,
                            onCheckedChange = onToggleCustomSm8635,
                            enabled = hasCustomSm8635Pte && !isBusy
                        )
                        Text(
                            text = if (hasCustomSm8635Pte) {
                                "Użyj własnego pliku SM8635 (4 MB VTCM)"
                            } else {
                                "Brak własnego pliku SM8635 .pte"
                            },
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                    OutlinedButton(
                        onClick = onPickCustomPte,
                        enabled = !isBusy
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Wczytaj .pte", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = onInitializeClick,
                enabled = !isBusy,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Download, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(
                    if (modelsReadyOnDisk) {
                        "Załaduj wybrany akcelerator do pamięci"
                    } else {
                        "Pobierz modele z HuggingFace i zainicjalizuj"
                    }
                )
            }
        }
    }
}
