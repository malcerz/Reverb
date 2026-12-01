package pl.reverb.npu.engine

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

object AudioIo {
    const val TARGET_SAMPLE_RATE = 24000

    @Volatile
    private var activeTrack: AudioTrack? = null

    @Volatile
    private var recordingFlag = false

    fun stopPlayback() {
        try {
            activeTrack?.pause()
            activeTrack?.flush()
            activeTrack?.release()
        } catch (_: Exception) {
        } finally {
            activeTrack = null
        }
    }

    suspend fun playPcm24k(samples: FloatArray) = withContext(Dispatchers.IO) {
        stopPlayback()
        if (samples.isEmpty()) return@withContext

        val minBuf = AudioTrack.getMinBufferSize(
            TARGET_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT
        ).coerceAtLeast(TARGET_SAMPLE_RATE * 4)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(TARGET_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        activeTrack = track
        try {
            track.play()
            var offset = 0
            val chunkSize = 4800
            while (offset < samples.size && activeTrack === track) {
                coroutineContext.ensureActive()
                val toWrite = min(chunkSize, samples.size - offset)
                val written = track.write(samples, offset, toWrite, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) break
                offset += written
            }
        } finally {
            if (activeTrack === track) {
                try {
                    track.stop()
                    track.release()
                } catch (_: Exception) {
                }
                activeTrack = null
            }
        }
    }

    fun stopRecordingSignal() {
        recordingFlag = false
    }

    @SuppressLint("MissingPermission")
    suspend fun recordMicrophone24k(
        maxDurationSec: Int = 15,
        onProgress: (elapsedSec: Float, levelDb: Float) -> Unit
    ): FloatArray = withContext(Dispatchers.IO) {
        val minBuf = AudioRecord.getMinBufferSize(
            TARGET_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4800 * 2)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            TARGET_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw IllegalStateException("Nie udało się zainicjalizować mikrofonu 24 kHz.")
        }

        val maxSamples = TARGET_SAMPLE_RATE * maxDurationSec
        val out = FloatArray(maxSamples)
        var count = 0
        val shortBuf = ShortArray(2400) // 100 ms per read

        recordingFlag = true
        try {
            recorder.startRecording()
            while (recordingFlag && count < maxSamples) {
                coroutineContext.ensureActive()
                val read = recorder.read(shortBuf, 0, min(shortBuf.size, maxSamples - count))
                if (read > 0) {
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val v = (shortBuf[i] / 32768.0f).coerceIn(-1f, 1f)
                        out[count++] = v
                        sumSq += (v * v).toDouble()
                    }
                    val rms = sqrt(sumSq / read)
                    val db = (20.0 * log10(rms + 1e-6)).toFloat().coerceIn(-60f, 0f)
                    onProgress(count.toFloat() / TARGET_SAMPLE_RATE, db)
                }
            }
        } finally {
            recordingFlag = false
            try {
                recorder.stop()
            } catch (_: Exception) {
            }
            recorder.release()
        }

        out.copyOfRange(0, count)
    }

    fun saveWav24k(file: File, samples: FloatArray) {
        val pcmBytes = ByteArray(samples.size * 2)
        val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) {
            val clamped = s.coerceIn(-1f, 1f)
            val s16 = (clamped * 32767f).toInt().coerceIn(-32768, 32767).toShort()
            bb.putShort(s16)
        }

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + pcmBytes.size)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM fmt chunk size
            putShort(1) // PCM = 1
            putShort(1) // Mono = 1
            putInt(TARGET_SAMPLE_RATE)
            putInt(TARGET_SAMPLE_RATE * 2)
            putShort(2) // Block align
            putShort(16) // Bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmBytes.size)
        }.array()

        FileOutputStream(file).use { out ->
            out.write(header)
            out.write(pcmBytes)
        }
    }

    suspend fun decodeAudioUriTo24kMono(context: Context, uri: Uri): FloatArray = withContext(Dispatchers.IO) {
        val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw IllegalArgumentException("Nie można odczytać pliku audio.")

        // Fast path for RIFF WAVE files (16-bit PCM or 32-bit float)
        if (rawBytes.size > 44 &&
            String(rawBytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(rawBytes, 8, 4, Charsets.US_ASCII) == "WAVE"
        ) {
            return@withContext parseWavAndResample(rawBytes)
        }

        // Fallback via Android MediaExtractor + MediaCodec for MP3 / M4A / OGG / FLAC
        val tempFile = File(context.cacheDir, "import_voice_tmp.bin")
        try {
            tempFile.writeBytes(rawBytes)
            decodeWithMediaCodecTo24kMono(tempFile)
        } finally {
            tempFile.delete()
        }
    }

    private fun parseWavAndResample(bytes: ByteArray): FloatArray {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var audioFormat = 1
        var channels = 1
        var sampleRate = TARGET_SAMPLE_RATE
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0

        while (pos + 8 <= bytes.size) {
            val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(pos + 4)
            val payloadStart = pos + 8
            if (chunkId == "fmt " && payloadStart + 16 <= bytes.size) {
                audioFormat = bb.getShort(payloadStart).toInt() and 0xFFFF
                channels = (bb.getShort(payloadStart + 2).toInt() and 0xFFFF).coerceAtLeast(1)
                sampleRate = bb.getInt(payloadStart + 4)
                bitsPerSample = bb.getShort(payloadStart + 14).toInt() and 0xFFFF
            } else if (chunkId == "data") {
                dataOffset = payloadStart
                dataSize = min(chunkSize, bytes.size - payloadStart)
                break
            }
            pos = payloadStart + chunkSize + (chunkSize and 1)
        }

        if (dataOffset < 0 || dataSize <= 0) {
            throw IllegalArgumentException("Nieprawidłowy nagłówek WAV (brak sekcji data).")
        }

        val bytesPerSample = (bitsPerSample / 8).coerceAtLeast(2)
        val frameStride = bytesPerSample * channels
        val totalFrames = dataSize / frameStride
        val mono = FloatArray(totalFrames)

        for (f in 0 until totalFrames) {
            var sum = 0f
            for (c in 0 until channels) {
                val off = dataOffset + f * frameStride + c * bytesPerSample
                val sample = when {
                    audioFormat == 3 && bitsPerSample == 32 -> bb.getFloat(off)
                    bitsPerSample == 16 -> bb.getShort(off) / 32768f
                    bitsPerSample == 24 -> {
                        val b0 = bytes[off].toInt() and 0xFF
                        val b1 = bytes[off + 1].toInt() and 0xFF
                        val b2 = bytes[off + 2].toInt() // signed MSB
                        ((b2 shl 16) or (b1 shl 8) or b0) / 8388608f
                    }
                    bitsPerSample == 32 -> bb.getInt(off) / 2147483648f
                    else -> throw IllegalArgumentException("Nieobsługiwany format WAV ($bitsPerSample-bit).")
                }
                sum += sample
            }
            mono[f] = (sum / channels).coerceIn(-1f, 1f)
        }

        return resampleLinear(mono, sampleRate, TARGET_SAMPLE_RATE)
    }

    private fun decodeWithMediaCodecTo24kMono(file: File): FloatArray {
        val extractor = MediaExtractor()
        extractor.setDataSource(file.absolutePath)
        var audioTrackIdx = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith("audio/")) {
                audioTrackIdx = i
                format = f
                break
            }
        }
        if (audioTrackIdx < 0 || format == null) {
            extractor.release()
            throw IllegalArgumentException("Nie znaleziono ścieżki audio w wybranym pliku.")
        }

        extractor.selectTrack(audioTrackIdx)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val srcSampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val pcmOut = ByteArrayOutputStream()
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false

        try {
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        val chunk = ByteArray(info.size)
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        outBuf.get(chunk)
                        pcmOut.write(chunk)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true
                    }
                }
            }
        } finally {
            codec.stop()
            codec.release()
            extractor.release()
        }

        val rawPcm = pcmOut.toByteArray()
        val bb = ByteBuffer.wrap(rawPcm).order(ByteOrder.LITTLE_ENDIAN)
        val totalFrames = rawPcm.size / (2 * channels)
        val mono = FloatArray(totalFrames)
        for (f in 0 until totalFrames) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += bb.getShort((f * channels + c) * 2) / 32768f
            }
            mono[f] = (sum / channels).coerceIn(-1f, 1f)
        }
        return resampleLinear(mono, srcSampleRate, TARGET_SAMPLE_RATE)
    }

    fun resampleLinear(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (srcRate == dstRate || input.isEmpty()) return input
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val outLen = max(1, (input.size / ratio).toInt())
        val out = FloatArray(outLen)
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx0 = floor(srcPos).toInt().coerceIn(0, input.lastIndex)
            val idx1 = min(idx0 + 1, input.lastIndex)
            val frac = (srcPos - idx0).toFloat()
            out[i] = input[idx0] * (1f - frac) + input[idx1] * frac
        }
        return out
    }
}
