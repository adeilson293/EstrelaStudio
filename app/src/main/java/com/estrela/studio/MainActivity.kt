package com.estrela.studio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack as AndroidAudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaRecorder
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.estrela.studio.audio.SilenceRemover
import com.estrela.studio.data.AudioTrack
import com.estrela.studio.data.TrackType
import com.estrela.studio.data.VoicePreset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.tanh

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF00E5FF),
                    secondary = Color(0xFFFF6D00),
                    background = Color(0xFF0D1117),
                    surface = Color(0xFF161B22)
                )
            ) {
                EstrelaStudioApp()
            }
        }
    }
}

private const val TARGET_SAMPLE_RATE = 44100

/**
 * Motor DSP completo para Spot Comercial e Vinhetas de Rádio.
 */
object RealAudioEngine {

    private var audioRecord: AudioRecord? = null
    private var isRecording = false
    private var recordThread: Thread? = null

    private var playbackTrack: AndroidAudioTrack? = null
    private var isPlaying = false
    private var playThread: Thread? = null

    @Volatile var djLowPassEnabled = false
    @Volatile var djTapeStopTriggered = false
    @Volatile var playbackSpeed = 1.0f

    fun startRecording(onFinished: (ShortArray) -> Unit, onError: (String) -> Unit) {
        if (isRecording) return
        val minBuf = AudioRecord.getMinBufferSize(
            TARGET_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        try {
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                TARGET_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, 8192)
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                onError("Microfone indisponível. Verifique as permissões.")
                return
            }
            audioRecord = recorder
            isRecording = true
            recorder.startRecording()

            val collected = ArrayList<Short>(TARGET_SAMPLE_RATE * 10)
            recordThread = Thread {
                val buf = ShortArray(2048)
                while (isRecording) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        for (i in 0 until read) collected.add(buf[i])
                    }
                }
                try {
                    recorder.stop()
                    recorder.release()
                } catch (_: Exception) {}
                val result = ShortArray(collected.size)
                for (i in collected.indices) result[i] = collected[i]
                onFinished(result)
            }
            recordThread?.start()
        } catch (e: Exception) {
            isRecording = false
            onError("Erro ao gravar: ${e.message}")
        }
    }

    fun stopRecording() {
        isRecording = false
    }

    fun decodeUriToPcm(context: Context, uri: Uri): ShortArray {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)
        var trackIndex = -1
        for (i in 0 until extractor.trackCount) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) {
                trackIndex = i
                break
            }
        }
        if (trackIndex < 0) {
            extractor.release()
            throw IllegalArgumentException("Nenhuma faixa de áudio encontrada.")
        }

        extractor.selectTrack(trackIndex)
        val format = extractor.getTrackFormat(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val srcSampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE))
            format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else TARGET_SAMPLE_RATE
        val srcChannels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val rawSamples = ArrayList<Short>(srcSampleRate * 10)
        val info = MediaCodec.BufferInfo()
        var isEos = false

        while (!isEos) {
            val inIndex = codec.dequeueInputBuffer(10000)
            if (inIndex >= 0) {
                val buf = codec.getInputBuffer(inIndex)!!
                val sampleSize = extractor.readSampleData(buf, 0)
                if (sampleSize < 0) {
                    codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                } else {
                    codec.queueInputBuffer(inIndex, 0, sampleSize, extractor.sampleTime, 0)
                    extractor.advance()
                }
            }

            var outIndex = codec.dequeueOutputBuffer(info, 10000)
            while (outIndex >= 0) {
                val outBuf = codec.getOutputBuffer(outIndex)!!
                val chunk = ByteArray(info.size)
                outBuf.get(chunk)
                outBuf.clear()

                val shortBuf = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val frameCount = shortBuf.remaining() / srcChannels
                for (f in 0 until frameCount) {
                    var sum = 0
                    for (c in 0 until srcChannels) sum += shortBuf.get().toInt()
                    rawSamples.add((sum / srcChannels).toShort())
                }

                codec.releaseOutputBuffer(outIndex, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    isEos = true
                    break
                }
                outIndex = codec.dequeueOutputBuffer(info, 0)
            }
        }

        codec.stop()
        codec.release()
        extractor.release()

        val rawArray = ShortArray(rawSamples.size)
        for (i in rawSamples.indices) rawArray[i] = rawSamples[i]

        return resample(rawArray, srcSampleRate, TARGET_SAMPLE_RATE)
    }

    private fun resample(input: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
        if (input.isEmpty() || srcRate == dstRate) return input
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val outLen = (input.size / ratio).toInt().coerceAtLeast(1)
        val out = ShortArray(outLen)
        for (i in 0 until outLen) {
            val pos = i * ratio
            val idx = pos.toInt().coerceIn(0, input.lastIndex)
            val nextIdx = (idx + 1).coerceIn(0, input.lastIndex)
            val frac = (pos - idx).toFloat()
            val sample = input[idx] * (1f - frac) + input[nextIdx] * frac
            out[i] = sample.toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    fun normalize(input: ShortArray): ShortArray {
        if (input.isEmpty()) return input
        var maxAmp = 1
        for (s in input) {
            val a = abs(s.toInt())
            if (a > maxAmp) maxAmp = a
        }
        val gain = (32767f * 0.92f) / maxAmp
        val out = ShortArray(input.size)
        for (i in input.indices) {
            out[i] = (input[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    fun applyFade(input: ShortArray, fadeIn: Boolean, durationMs: Int = 1000): ShortArray {
        if (input.isEmpty()) return input
        val out = input.copyOf()
        val fadeSamples = minOf(out.size / 2, (TARGET_SAMPLE_RATE * durationMs) / 1000)
        if (fadeSamples <= 0) return out
        if (fadeIn) {
            for (i in 0 until fadeSamples) {
                out[i] = (out[i] * (i.toFloat() / fadeSamples)).toInt().toShort()
            }
        } else {
            val start = out.size - fadeSamples
            for (i in 0 until fadeSamples) {
                out[start + i] = (out[start + i] * (1f - i.toFloat() / fadeSamples)).toInt().toShort()
            }
        }
        return out
    }

    fun trimRange(input: ShortArray, startRatio: Float, endRatio: Float): ShortArray {
        if (input.isEmpty()) return input
        val s = (input.size * startRatio).toInt().coerceIn(0, input.lastIndex)
        val e = (input.size * endRatio).toInt().coerceIn(s + 1, input.size)
        return input.copyOfRange(s, e)
    }

    fun cutOutRange(input: ShortArray, startRatio: Float, endRatio: Float): ShortArray {
        if (input.isEmpty()) return input
        val s = (input.size * startRatio).toInt().coerceIn(0, input.lastIndex)
        val e = (input.size * endRatio).toInt().coerceIn(s, input.size)
        return input.copyOfRange(0, s) + input.copyOfRange(e, input.size)
    }

    fun applyEchoReverb(input: ShortArray, delayMs: Int = 210, decay: Float = 0.36f): ShortArray {
        if (input.isEmpty()) return input
        val out = ShortArray(input.size)
        val delaySamples = (TARGET_SAMPLE_RATE * delayMs) / 1000
        for (i in input.indices) {
            val dry = input[i].toFloat()
            val wet = if (i >= delaySamples) out[i - delaySamples] * decay else 0f
            out[i] = (dry + wet).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    /**
     * Efeito Stutter (gagueira de vinheta: ex. "E-E-E-Evolution").
     */
    fun applyStutter(
        input: ShortArray,
        startRatio: Float,
        sliceMs: Int = 115,
        repeats: Int = 4
    ): ShortArray {
        if (input.isEmpty()) return input
        val startIdx = (input.size * startRatio).toInt().coerceIn(0, input.lastIndex)
        val sliceLen = minOf((TARGET_SAMPLE_RATE * sliceMs) / 1000, input.size - startIdx).coerceAtLeast(1)
        val fadeLen = minOf(sliceLen / 6, 180)
        val slice = ShortArray(sliceLen)
        for (i in 0 until sliceLen) {
            var s = input[startIdx + i].toFloat()
            if (fadeLen > 0) {
                if (i < fadeLen) s *= i.toFloat() / fadeLen
                else if (i > sliceLen - fadeLen) s *= (sliceLen - i).toFloat() / fadeLen
            }
            slice[i] = s.toInt().coerceIn(-32768, 32767).toShort()
        }
        val before = input.copyOfRange(0, startIdx)
        val after = input.copyOfRange(startIdx, input.size)
        val repeated = ShortArray(sliceLen * repeats)
        for (r in 0 until repeats) {
            System.arraycopy(slice, 0, repeated, r * sliceLen, sliceLen)
        }
        return before + repeated + after
    }

    /**
     * Efeito Flanger de transição DJ (varredura metálica/espacial).
     */
    fun applyFlanger(input: ShortArray, rateHz: Float = 0.7f, depthMs: Float = 3.5f): ShortArray {
        if (input.isEmpty()) return input
        val out = ShortArray(input.size)
        val maxDelay = ((TARGET_SAMPLE_RATE * depthMs) / 1000f).toInt().coerceAtLeast(4)
        for (i in input.indices) {
            val lfo = (0.5 + 0.5 * sin(2.0 * PI * rateHz * i / TARGET_SAMPLE_RATE)).toFloat()
            val delay = (1 + (lfo * maxDelay)).toInt().coerceAtMost(maxDelay)
            val wet = if (i >= delay) input[i - delay] * 0.65f else 0f
            val mix = input[i] * 0.75f + wet
            out[i] = mix.toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    /**
     * Efeito Scratch Virtual (puxada rápida para frente e para trás).
     */
    fun applyScratch(input: ShortArray, startRatio: Float): ShortArray {
        if (input.isEmpty()) return input
        val startIdx = (input.size * startRatio).toInt().coerceIn(0, input.lastIndex)
        val scratchLen = minOf((TARGET_SAMPLE_RATE * 0.28f).toInt(), input.size - startIdx).coerceAtLeast(1)
        val segment = input.copyOfRange(startIdx, startIdx + scratchLen)
        val scratchBuf = ArrayList<Short>(scratchLen * 4)

        // Frente rápida -> Trás rápido -> Frente -> Trás curto
        val passes = listOf(1.6f, -1.8f, 1.4f, -1.3f)
        for (spd in passes) {
            var pos = if (spd > 0f) 0f else (segment.lastIndex).toFloat()
            while (pos >= 0f && pos <= segment.lastIndex) {
                scratchBuf.add(segment[pos.toInt()])
                pos += spd
            }
        }
        val before = input.copyOfRange(0, startIdx)
        val after = input.copyOfRange(startIdx + scratchLen, input.size)
        return before + scratchBuf.toShortArray() + after
    }

    /**
     * Inverte o áudio (Reverse) para criar efeito de entrada / riser.
     */
    fun applyReverse(input: ShortArray): ShortArray {
        val out = ShortArray(input.size)
        for (i in input.indices) out[i] = input[input.lastIndex - i]
        return out
    }

    /**
     * Reforço de Grave / Peso (Bass Boost).
     */
    fun applyBassBoost(input: ShortArray, amount: Float = 0.75f): ShortArray {
        if (input.isEmpty()) return input
        val out = ShortArray(input.size)
        var lp = 0f
        for (i in input.indices) {
            val x = input[i] / 32768f
            lp += 0.028f * (x - lp)
            val boosted = tanh(((x + lp * amount) * 1.15f).toDouble()).toFloat() * 0.94f
            out[i] = (boosted * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    fun removeSilence(pcm: ShortArray): ShortArray {
        if (pcm.isEmpty()) return pcm
        val ranges = SilenceRemover.detectSpeechRanges(
            samples = pcm,
            sampleRate = TARGET_SAMPLE_RATE,
            thresholdDb = -38f,
            minSilenceDurationMs = 350L,
            paddingBeforeMs = 50L,
            paddingAfterMs = 80L
        )
        if (ranges.isEmpty()) return pcm
        val out = ArrayList<Short>(pcm.size)
        for (r in ranges) {
            val s = ((r.startMs * TARGET_SAMPLE_RATE) / 1000L).toInt().coerceIn(0, pcm.size)
            val e = ((r.endMs * TARGET_SAMPLE_RATE) / 1000L).toInt().coerceIn(s, pcm.size)
            val len = e - s
            val fadeLen = minOf(len / 4, (TARGET_SAMPLE_RATE * 0.012f).toInt())
            for (i in 0 until len) {
                var sample = pcm[s + i].toFloat()
                if (fadeLen > 0) {
                    if (i < fadeLen) sample *= i.toFloat() / fadeLen
                    else if (i > len - fadeLen) sample *= (len - i).toFloat() / fadeLen
                }
                out.add(sample.toInt().coerceIn(-32768, 32767).toShort())
            }
        }
        return out.toShortArray()
    }

    fun applyVoicePreset(input: ShortArray, preset: VoicePreset): ShortArray {
        if (preset == VoicePreset.NONE || input.isEmpty()) return input
        val out = ShortArray(input.size)

        var prevIn = 0f
        var prevHp = 0f
        val rcHp = 1f / (2f * PI.toFloat() * 70f)
        val dt = 1f / TARGET_SAMPLE_RATE
        val alphaHp = rcHp / (rcHp + dt)

        var lpState = 0f
        val alphaLp = 0.032f

        var env = 0f
        val (drive, bassBoost, presenceBoost) = when (preset) {
            VoicePreset.NATURAL_CLEAN -> Triple(1.1f, 0.15f, 0.08f)
            VoicePreset.RADIO_FM_FULL -> Triple(1.45f, 0.48f, 0.16f)
            VoicePreset.COMMERCIAL_IMPACT -> Triple(1.75f, 0.60f, 0.22f)
            else -> Triple(1.0f, 0.0f, 0.0f)
        }

        for (i in input.indices) {
            val x = input[i] / 32768f
            val hp = alphaHp * (prevHp + x - prevIn)
            prevIn = x
            prevHp = hp

            lpState += alphaLp * (hp - lpState)
            val highs = hp - lpState
            var processed = hp + (lpState * bassBoost) + (highs * presenceBoost)

            val level = abs(processed)
            env = if (level > env) env * 0.90f + level * 0.10f else env * 0.9992f
            val gain = if (env > 0.24f) 0.24f / (env * 0.65f + 0.08f) else 1.0f
            processed *= gain * drive

            processed = tanh(processed.toDouble()).toFloat() * 0.94f
            out[i] = (processed * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    fun mixTracks(tracks: List<AudioTrack>, trackBuffers: Map<String, ShortArray>): ShortArray {
        val maxLen = trackBuffers.values.maxOfOrNull { it.size } ?: 0
        if (maxLen == 0) return ShortArray(0)

        val out = ShortArray(maxLen)
        var duckEnv = 1.0f
        val voiceBuf = tracks.firstOrNull { it.type == TrackType.VOICE }?.let { trackBuffers[it.id] }

        for (i in 0 until maxLen) {
            val voiceSample = if (voiceBuf != null && i < voiceBuf.size) voiceBuf[i] / 32768f else 0f
            val targetDuck = if (abs(voiceSample) > 0.03f) 0.28f else 1.0f
            duckEnv += (targetDuck - duckEnv) * 0.002f

            var mix = 0f
            for (t in tracks) {
                if (t.isMuted) continue
                val buf = trackBuffers[t.id]
                if (buf == null || i >= buf.size) continue
                var s = (buf[i] / 32768f) * t.volume
                if (t.type == TrackType.MUSIC && t.autoDuckingEnabled) s *= duckEnv
                mix += s
            }
            mix = tanh(mix.toDouble()).toFloat() * 0.95f
            out[i] = (mix * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    fun startPlayback(
        pcm: ShortArray,
        onProgress: (Float) -> Unit,
        onFinished: () -> Unit
    ) {
        stopPlayback()
        if (pcm.isEmpty()) {
            onFinished()
            return
        }
        isPlaying = true
        val minBuf = AndroidAudioTrack.getMinBufferSize(
            TARGET_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val track = AndroidAudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(TARGET_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf * 2, 8192))
            .setTransferMode(AndroidAudioTrack.MODE_STREAM)
            .build()

        playbackTrack = track
        track.play()

        playThread = Thread {
            var pos = 0f
            var tapeSpeed = 1.0f
            var lp = 0f
            val chunkSize = 1024
            val outBuf = ShortArray(chunkSize)

            while (isPlaying && pos.toInt() < pcm.size) {
                for (i in 0 until chunkSize) {
                    val idx = pos.toInt()
                    if (idx >= pcm.size) {
                        outBuf[i] = 0
                        continue
                    }
                    var s = pcm[idx] / 32768f

                    if (djLowPassEnabled) {
                        lp += 0.045f * (s - lp)
                        s = lp
                    }

                    var currentStep = playbackSpeed
                    if (djTapeStopTriggered) {
                        tapeSpeed = (tapeSpeed - 0.000045f).coerceAtLeast(0.0f)
                        currentStep *= tapeSpeed
                        if (tapeSpeed <= 0.01f) {
                            isPlaying = false
                            djTapeStopTriggered = false
                            break
                        }
                    }

                    outBuf[i] = (s * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                    pos += currentStep
                }
                if (isPlaying) {
                    track.write(outBuf, 0, chunkSize)
                    onProgress((pos / pcm.size).coerceIn(0f, 1f))
                }
            }
            try {
                track.stop()
                track.release()
            } catch (_: Exception) {}
            isPlaying = false
            onProgress(0f)
            onFinished()
        }
        playThread?.start()
    }

    fun stopPlayback() {
        isPlaying = false
        djTapeStopTriggered = false
        try {
            playbackTrack?.pause()
            playbackTrack?.flush()
            playbackTrack?.release()
        } catch (_: Exception) {}
        playbackTrack = null
    }

    fun exportWav(pcm: ShortArray, fileName: String): File {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, fileName)
        val dataSize = pcm.size * 2
        FileOutputStream(file).use { fos ->
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray())
            header.putInt(36 + dataSize)
            header.put("WAVE".toByteArray())
            header.put("fmt ".toByteArray())
            header.putInt(16)
            header.putShort(1)
            header.putShort(1)
            header.putInt(TARGET_SAMPLE_RATE)
            header.putInt(TARGET_SAMPLE_RATE * 2)
            header.putShort(2)
            header.putShort(16)
            header.put("data".toByteArray())
            header.putInt(dataSize)
            fos.write(header.array())
            val byteBuf = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
            for (s in pcm) byteBuf.putShort(s)
            fos.write(byteBuf.array())
        }
        return file
    }
}

@Composable
fun EstrelaStudioApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var selectedTab by remember { mutableStateOf(0) } // 0 = Editor Spot | 1 = Multipista
    var tracks by remember {
        mutableStateOf(
            listOf(
                AudioTrack("1", "Voz / Locução", TrackType.VOICE, volume = 1.0f, activePreset = VoicePreset.NONE),
                AudioTrack("2", "Trilha / BG", TrackType.MUSIC, volume = 0.65f, autoDuckingEnabled = true),
                AudioTrack("3", "Efeitos / Vinhetas", TrackType.SFX, volume = 0.9f)
            )
        )
    }

    val trackBuffers = remember { mutableStateMapOf<String, ShortArray>() }
    val undoStack = remember { mutableStateListOf<ShortArray>() }
    var activeImportTrackId by remember { mutableStateOf("1") }

    var statusText by remember { mutableStateOf("Abra um áudio ou grave sua voz para produzir seu spot") }
    var isRecording by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var playProgress by remember { mutableStateOf(0f) }
    var djFilterOn by remember { mutableStateOf(false) }
    var selStart by remember { mutableStateOf(0f) }
    var selEnd by remember { mutableStateOf(1f) }
    var speedSlider by remember { mutableStateOf(1.0f) }

    val mainVoice = trackBuffers["1"]

    fun pushUndo() {
        mainVoice?.let {
            if (undoStack.size > 12) undoStack.removeAt(0)
            undoStack.add(it.copyOf())
        }
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            isRecording = true
            statusText = "Gravando locução..."
            RealAudioEngine.startRecording(
                onFinished = { pcm ->
                    pushUndo()
                    trackBuffers["1"] = pcm
                    selStart = 0f; selEnd = 1f
                    statusText = "Gravação salva (${String.format("%.1f", pcm.size / TARGET_SAMPLE_RATE.toFloat())} s)"
                },
                onError = { err ->
                    isRecording = false
                    statusText = err
                }
            )
        } else {
            statusText = "Permissão de microfone negada."
        }
    }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            statusText = "Carregando áudio..."
            scope.launch {
                try {
                    val pcm = withContext(Dispatchers.IO) {
                        RealAudioEngine.decodeUriToPcm(context, uri)
                    }
                    if (activeImportTrackId == "1") {
                        pushUndo()
                        selStart = 0f; selEnd = 1f
                    }
                    trackBuffers[activeImportTrackId] = pcm
                    statusText = "Áudio carregado (${String.format("%.1f", pcm.size / TARGET_SAMPLE_RATE.toFloat())} s) • 44.1 kHz"
                } catch (e: Exception) {
                    statusText = "Erro ao abrir: ${e.message}"
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0D1117))
    ) {
        // Cabeçalho
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF161B22))
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Estrela Studio Spot", color = Color(0xFF00E5FF), fontWeight = FontWeight.Bold, fontSize = 18.sp)
                Text(statusText, color = Color(0xFF8B949E), fontSize = 11.sp, maxLines = 1)
            }
            IconButton(
                onClick = {
                    activeImportTrackId = "1"
                    filePicker.launch(arrayOf("audio/*"))
                }
            ) {
                Icon(Icons.Default.FolderOpen, contentDescription = "Abrir", tint = Color.White)
            }
            IconButton(
                onClick = {
                    if (undoStack.isNotEmpty()) {
                        trackBuffers["1"] = undoStack.removeAt(undoStack.lastIndex)
                        statusText = "Última ação desfeita"
                    } else {
                        statusText = "Nada para desfazer"
                    }
                }
            ) {
                Icon(Icons.Default.Undo, contentDescription = "Desfazer", tint = if (undoStack.isNotEmpty()) Color.White else Color.Gray)
            }
            Button(
                onClick = {
                    if (trackBuffers.isEmpty()) {
                        statusText = "Grave ou abra um áudio antes!"
                        return@Button
                    }
                    scope.launch {
                        statusText = "Exportando spot..."
                        try {
                            val file = withContext(Dispatchers.IO) {
                                val data = if (selectedTab == 1) RealAudioEngine.mixTracks(tracks, trackBuffers)
                                else (trackBuffers["1"] ?: ShortArray(0))
                                RealAudioEngine.exportWav(data, "EstrelaSpot_${System.currentTimeMillis()}.wav")
                            }
                            statusText = "Salvo em Downloads: ${file.name}"
                        } catch (e: Exception) {
                            statusText = "Erro: ${e.message}"
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF6D00)),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Text("Salvar", fontSize = 12.sp)
            }
        }

        // Abas
        TabRow(selectedTabIndex = selectedTab, containerColor = Color(0xFF161B22)) {
            Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Editor Spot") })
            Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Multipista") })
        }

        if (selectedTab == 0) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Waveform
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(160.dp)
                        .background(Color(0xFF010409), RoundedCornerShape(10.dp))
                        .padding(8.dp)
                ) {
                    if (mainVoice == null || mainVoice.isEmpty()) {
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(Icons.Default.GraphicEq, contentDescription = null, tint = Color(0xFF30363D), modifier = Modifier.size(44.dp))
                            Text("Toque na pasta ou grave para ver a onda sonora", color = Color(0xFF8B949E), fontSize = 12.sp)
                        }
                    } else {
                        WaveformView(mainVoice, playProgress, selStart, selEnd)
                    }
                }

                if (mainVoice != null && mainVoice.isNotEmpty()) {
                    val totalSecs = mainVoice.size / TARGET_SAMPLE_RATE.toFloat()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF161B22), RoundedCornerShape(10.dp))
                            .padding(10.dp)
                    ) {
                        Text(
                            "Seleção: ${String.format("%.1f", selStart * totalSecs)}s → ${String.format("%.1f", selEnd * totalSecs)}s (Total: ${String.format("%.1f", totalSecs)}s)",
                            color = Color(0xFF00E5FF),
                            fontSize = 12.sp
                        )
                        RangeSlider(
                            value = selStart..selEnd,
                            onValueChange = { selStart = it.start; selEnd = it.endInclusive }
                        )
                    }
                }

                // === EDIÇÃO BÁSICA ===
                Text("EDIÇÃO E LIMPEZA", color = Color(0xFF8B949E), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorToolBtn("Aparar", Icons.Default.Crop, Modifier.weight(1f)) {
                        mainVoice?.let {
                            pushUndo()
                            trackBuffers["1"] = RealAudioEngine.trimRange(it, selStart, selEnd)
                            selStart = 0f; selEnd = 1f
                            statusText = "Áudio aparado"
                        }
                    }
                    EditorToolBtn("Cortar", Icons.Default.ContentCut, Modifier.weight(1f)) {
                        mainVoice?.let {
                            pushUndo()
                            trackBuffers["1"] = RealAudioEngine.cutOutRange(it, selStart, selEnd)
                            selStart = 0f; selEnd = 1f
                            statusText = "Trecho cortado"
                        }
                    }
                    EditorToolBtn("Silêncio", Icons.Default.AutoFixHigh, Modifier.weight(1f)) {
                        mainVoice?.let {
                            scope.launch {
                                pushUndo()
                                trackBuffers["1"] = withContext(Dispatchers.Default) { RealAudioEngine.removeSilence(it) }
                                statusText = "Silêncios removidos"
                            }
                        }
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorToolBtn("Normalizar", Icons.Default.Equalizer, Modifier.weight(1f)) {
                        mainVoice?.let {
                            pushUndo()
                            trackBuffers["1"] = RealAudioEngine.normalize(it)
                            statusText = "Volume normalizado"
                        }
                    }
                    EditorToolBtn("Fade In", Icons.Default.TrendingUp, Modifier.weight(1f)) {
                        mainVoice?.let {
                            pushUndo()
                            trackBuffers["1"] = RealAudioEngine.applyFade(it, true)
                            statusText = "Fade In aplicado"
                        }
                    }
                    EditorToolBtn("Fade Out", Icons.Default.TrendingDown, Modifier.weight(1f)) {
                        mainVoice?.let {
                            pushUndo()
                            trackBuffers["1"] = RealAudioEngine.applyFade(it, false)
                            statusText = "Fade Out aplicado"
                        }
                    }
                }

                // === VOZ E PRESSÃO DE RÁDIO ===
                Text("VOZ DE SPOT / RÁDIO", color = Color(0xFF8B949E), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorToolBtn("Voz Rádio FM", Icons.Default.RecordVoiceOver, Modifier.weight(1f)) {
                        mainVoice?.let {
                            pushUndo()
                            trackBuffers["1"] = RealAudioEngine.applyVoicePreset(it, VoicePreset.RADIO_FM_FULL)
                            statusText = "Preset Voz Rádio FM aplicado"
                        }
                    }
                    EditorToolBtn("Voz Impacto", Icons.Default.Campaign, Modifier.weight(1f)) {
                        mainVoice?.let {
                            pushUndo()
                            trackBuffers["1"] = RealAudioEngine.applyVoicePreset(it, VoicePreset.COMMERCIAL_IMPACT)
                            statusText = "Preset Comercial Impacto aplicado"
                        }
                    }
                    EditorToolBtn("Eco / Reverb", Icons.Default.SurroundSound, Modifier.weight(1f)) {
                        mainVoice?.let {
                            pushUndo()
                            trackBuffers["1"] = RealAudioEngine.applyEchoReverb(it)
                            statusText = "Eco / Reverb aplicado"
                        }
                    }
                }

                // === EFEITOS DJ / VINHETA (Stutter, Flanger, Scratch, Reverse, Grave) ===
                Text("EFEITOS DJ E VINHETA", color = Color(0xFFFF6D00), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorToolBtn("Stutter", Icons.Default.Repeat, Modifier.weight(1f)) {
                        mainVoice?.let {
                            pushUndo()
                            trackBuffers["1"] = RealAudioEngine.applyStutter(it, selStart)
                            statusText = "Efeito Stutter (gagueira) aplicado no início da seleção"
                        }
                    }
                    EditorToolBtn("Flanger", Icons.Default.Waves, Modifier.weight(1f)) {
                        mainVoice?.let {
                            pushUndo()
                            trackBuffers["1"] = RealAudioEngine.applyFlanger(it)
                            statusText = "Flanger DJ aplicado"
                        }
                    }
                    EditorToolBtn("Scratch", Icons.Default.Album, Modifier.weight(1f)) {
                        mainVoice?.let {
                            pushUndo()
                            trackBuffers["1"] = RealAudioEngine.applyScratch(it, selStart)
                            statusText = "Scratch virtual aplicado na seleção"
                        }
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    EditorToolBtn("Reverse", Icons.Default.FastRewind, Modifier.weight(1f)) {
                        mainVoice?.let {
                            pushUndo()
                            trackBuffers["1"] = RealAudioEngine.applyReverse(it)
                            statusText = "Áudio invertido (Reverse)"
                        }
                    }
                    EditorToolBtn("+ Grave", Icons.Default.Speaker, Modifier.weight(1f)) {
                        mainVoice?.let {
                            pushUndo()
                            trackBuffers["1"] = RealAudioEngine.applyBassBoost(it)
                            statusText = "Reforço de grave aplicado"
                        }
                    }
                    EditorToolBtn(
                        if (djFilterOn) "Filtro: ON" else "Filtro DJ",
                        Icons.Default.GraphicEq,
                        Modifier.weight(1f)
                    ) {
                        djFilterOn = !djFilterOn
                        RealAudioEngine.djLowPassEnabled = djFilterOn
                        statusText = if (djFilterOn) "Filtro DJ Low-Pass LIGADO" else "Filtro DJ desligado"
                    }
                }

                // Controle de velocidade + Tape Stop ao vivo
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF161B22), RoundedCornerShape(10.dp))
                        .padding(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Velocidade / Tom ao vivo: ${String.format("%.2fx", speedSlider)}", color = Color.White, fontSize = 12.sp)
                        TextButton(onClick = {
                            if (isPlaying) {
                                RealAudioEngine.djTapeStopTriggered = true
                                statusText = "Tape Stop acionado!"
                            } else {
                                statusText = "Dê Play para usar Tape Stop"
                            }
                        }) {
                            Text("Tape Stop", color = Color(0xFFFF6D00), fontSize = 12.sp)
                        }
                    }
                    Slider(
                        value = speedSlider,
                        onValueChange = {
                            speedSlider = it
                            RealAudioEngine.playbackSpeed = it
                        },
                        valueRange = 0.6f..1.5f
                    )
                }
            }
        } else {
            // === ABA MULTIPISTA ===
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(tracks, key = { it.id }) { track ->
                    val secs = (trackBuffers[track.id]?.size ?: 0) / TARGET_SAMPLE_RATE.toFloat()
                    TrackCard(
                        track = track,
                        durationSecs = secs,
                        onImportClick = {
                            activeImportTrackId = track.id
                            filePicker.launch(arrayOf("audio/*"))
                        },
                        onVolumeChange = { newVol ->
                            tracks = tracks.map { if (it.id == track.id) it.copy(volume = newVol) else it }
                        },
                        onToggleMute = {
                            tracks = tracks.map { if (it.id == track.id) it.copy(isMuted = !it.isMuted) else it }
                        },
                        onToggleDucking = {
                            tracks = tracks.map {
                                if (it.id == track.id) it.copy(autoDuckingEnabled = !it.autoDuckingEnabled) else it
                            }
                        }
                    )
                }
            }
        }

        // Barra Inferior (Play / Stop / Gravar)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF161B22))
                .padding(vertical = 10.dp, horizontal = 20.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = {
                    if (isPlaying) {
                        RealAudioEngine.stopPlayback()
                        isPlaying = false
                        statusText = "Parado"
                    } else {
                        val audioToPlay = if (selectedTab == 1) {
                            RealAudioEngine.mixTracks(tracks, trackBuffers)
                        } else {
                            trackBuffers["1"]
                        }
                        if (audioToPlay == null || audioToPlay.isEmpty()) {
                            statusText = "Abra ou grave um áudio primeiro"
                            return@IconButton
                        }
                        isPlaying = true
                        statusText = "Reproduzindo..."
                        RealAudioEngine.startPlayback(
                            pcm = audioToPlay,
                            onProgress = { playProgress = it },
                            onFinished = {
                                isPlaying = false
                                statusText = "Fim da reprodução"
                            }
                        )
                    }
                }
            ) {
                Icon(
                    if (isPlaying) Icons.Default.Stop else Icons.Default.PlayArrow,
                    contentDescription = "Play/Stop",
                    tint = Color(0xFF00E5FF),
                    modifier = Modifier.size(36.dp)
                )
            }

            Button(
                onClick = {
                    if (isRecording) {
                        RealAudioEngine.stopRecording()
                        isRecording = false
                    } else {
                        val hasPerm = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.RECORD_AUDIO
                        ) == PackageManager.PERMISSION_GRANTED
                        if (hasPerm) {
                            isRecording = true
                            statusText = "Gravando locução..."
                            RealAudioEngine.startRecording(
                                onFinished = { pcm ->
                                    pushUndo()
                                    trackBuffers["1"] = pcm
                                    selStart = 0f; selEnd = 1f
                                    statusText = "Gravação salva (${String.format("%.1f", pcm.size / TARGET_SAMPLE_RATE.toFloat())} s)"
                                },
                                onError = { err ->
                                    isRecording = false
                                    statusText = err
                                }
                            )
                        } else {
                            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isRecording) Color(0xFFFFAB00) else Color(0xFFD50000)
                )
            ) {
                Icon(
                    if (isRecording) Icons.Default.Stop else Icons.Default.Mic,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(if (isRecording) "Parar" else "Gravar")
            }
        }
    }
}

@Composable
fun WaveformView(
    samples: ShortArray,
    playProgress: Float,
    selStart: Float,
    selEnd: Float
) {
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val midY = h / 2f

        drawRect(
            color = Color(0xFF00E5FF).copy(alpha = 0.14f),
            topLeft = Offset(selStart * w, 0f),
            size = androidx.compose.ui.geometry.Size(((selEnd - selStart) * w).coerceAtLeast(0f), h)
        )

        val bars = 140
        val step = (samples.size / bars).coerceAtLeast(1)
        val barWidth = w / bars

        for (i in 0 until bars) {
            val start = i * step
            var peak = 0
            for (j in start until minOf(start + step, samples.size)) {
                val a = abs(samples[j].toInt())
                if (a > peak) peak = a
            }
            val norm = (peak / 32768f).coerceIn(0.02f, 1f)
            val barH = norm * midY * 0.92f
            val x = i * barWidth
            drawLine(
                color = Color(0xFF00E5FF),
                start = Offset(x, midY - barH),
                end = Offset(x, midY + barH),
                strokeWidth = (barWidth * 0.65f).coerceAtLeast(1.5f)
            )
        }

        if (playProgress > 0f) {
            val px = playProgress * w
            drawLine(
                color = Color(0xFFFF6D00),
                start = Offset(px, 0f),
                end = Offset(px, h),
                strokeWidth = 3f
            )
        }
    }
}

@Composable
fun EditorToolBtn(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .background(Color(0xFF161B22), RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, contentDescription = label, tint = Color(0xFF00E5FF), modifier = Modifier.size(20.dp))
        Spacer(Modifier.height(4.dp))
        Text(label, color = Color.White, fontSize = 11.sp, maxLines = 1)
    }
}

@Composable
fun TrackCard(
    track: AudioTrack,
    durationSecs: Float,
    onImportClick: () -> Unit,
    onVolumeChange: (Float) -> Unit,
    onToggleMute: () -> Unit,
    onToggleDucking: () -> Unit
) {
    val accent = when (track.type) {
        TrackType.VOICE -> Color(0xFF00E5FF)
        TrackType.MUSIC -> Color(0xFF00C853)
        TrackType.SFX -> Color(0xFFFFAB00)
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0xFF161B22)),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).background(accent, RoundedCornerShape(5.dp)))
                    Spacer(Modifier.width(8.dp))
                    Column {
                        Text(track.name, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(
                            if (durationSecs > 0f) "${String.format("%.1f", durationSecs)} s" else "Vazia",
                            color = Color(0xFF8B949E),
                            fontSize = 11.sp
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconButton(onClick = onImportClick, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Default.FolderOpen, contentDescription = "Importar", tint = accent, modifier = Modifier.size(18.dp))
                    }
                    FilterChip(
                        selected = track.isMuted,
                        onClick = onToggleMute,
                        label = { Text(if (track.isMuted) "MUTE" else "ON", fontSize = 10.sp) }
                    )
                    if (track.type == TrackType.MUSIC) {
                        FilterChip(
                            selected = track.autoDuckingEnabled,
                            onClick = onToggleDucking,
                            label = { Text("DUCK", fontSize = 10.sp) }
                        )
                    }
                }
            }
            Slider(value = track.volume, onValueChange = onVolumeChange, valueRange = 0f..1.5f)
        }
    }
}
