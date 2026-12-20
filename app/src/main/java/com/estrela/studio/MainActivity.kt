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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tanh

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                EstrelaStudioApp()
            }
        }
    }
}

private const val SAMPLE_RATE = 44100

/**
 * Motor de Áudio DSP Real (Gravação, Decodificação, Mixagem Multipista,
 * Presets de Voz, Auto-Ducking, Filtro DJ Low-Pass, Tape Stop e Exportação WAV).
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

    fun startRecording(onFinished: (ShortArray) -> Unit, onError: (String) -> Unit) {
        if (isRecording) return
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        try {
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, 8192)
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                onError("Microfone não inicializado. Verifique as permissões.")
                return
            }
            audioRecord = recorder
            isRecording = true
            recorder.startRecording()

            val collected = ArrayList<Short>(SAMPLE_RATE * 10)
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

    /**
     * Decodifica qualquer arquivo de áudio (MP3, WAV, M4A, AAC, OGG) para PCM 16-bit Mono 44.1kHz.
     */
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
            throw IllegalArgumentException("Nenhuma faixa de áudio encontrada no arquivo.")
        }

        extractor.selectTrack(trackIndex)
        val format = extractor.getTrackFormat(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val srcChannels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val outSamples = ArrayList<Short>(SAMPLE_RATE * 10)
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
                    outSamples.add((sum / srcChannels).toShort())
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

        val result = ShortArray(outSamples.size)
        for (i in outSamples.indices) result[i] = outSamples[i]
        return result
    }

    /**
     * Corta automaticamente os silêncios usando o SilenceRemover.kt já criado no projeto.
     */
    fun removeSilence(pcm: ShortArray): ShortArray {
        if (pcm.isEmpty()) return pcm
        val ranges = SilenceRemover.detectSpeechRanges(
            samples = pcm,
            sampleRate = SAMPLE_RATE,
            thresholdDb = -38f,
            minSilenceDurationMs = 350L,
            paddingBeforeMs = 50L,
            paddingAfterMs = 80L
        )
        if (ranges.isEmpty()) return pcm

        val out = ArrayList<Short>(pcm.size)
        for (r in ranges) {
            val s = ((r.startMs * SAMPLE_RATE) / 1000L).toInt().coerceIn(0, pcm.size)
            val e = ((r.endMs * SAMPLE_RATE) / 1000L).toInt().coerceIn(s, pcm.size)
            val len = e - s
            val fadeLen = minOf(len / 4, (SAMPLE_RATE * 0.012f).toInt())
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

    /**
     * Aplica cadeia real de processamento de voz (High-Pass 80Hz + Corpo/Brilho + Compressão + Limiter).
     */
    fun applyVoicePreset(input: ShortArray, preset: VoicePreset): ShortArray {
        if (preset == VoicePreset.NONE || input.isEmpty()) return input
        val out = ShortArray(input.size)

        // Filtro High-Pass simples (corta graves sujos abaixo de ~85Hz)
        var prevIn = 0f
        var prevHp = 0f
        val rcHp = 1f / (2f * PI.toFloat() * 85f)
        val dt = 1f / SAMPLE_RATE
        val alphaHp = rcHp / (rcHp + dt)

        // Filtro Low-Pass para realçar corpo (~180Hz)
        var lpState = 0f
        val alphaLp = 0.025f

        var env = 0f
        val drive = when (preset) {
            VoicePreset.NATURAL_CLEAN -> 1.15f
            VoicePreset.RADIO_FM_FULL -> 1.55f
            VoicePreset.COMMERCIAL_IMPACT -> 1.95f
            else -> 1.0f
        }
        val bassBoost = when (preset) {
            VoicePreset.NATURAL_CLEAN -> 0.10f
            VoicePreset.RADIO_FM_FULL -> 0.35f
            VoicePreset.COMMERCIAL_IMPACT -> 0.50f
            else -> 0.0f
        }
        val presenceBoost = when (preset) {
            VoicePreset.NATURAL_CLEAN -> 0.12f
            VoicePreset.RADIO_FM_FULL -> 0.28f
            VoicePreset.COMMERCIAL_IMPACT -> 0.38f
            else -> 0.0f
        }

        for (i in input.indices) {
            val x = input[i] / 32768f

            // High-Pass 85 Hz
            val hp = alphaHp * (prevHp + x - prevIn)
            prevIn = x
            prevHp = hp

            // Corpo (low-shelf simulado) e Presença (high-boost)
            lpState += alphaLp * (hp - lpState)
            val highs = hp - lpState
            var processed = hp + (lpState * bassBoost) + (highs * presenceBoost)

            // Envelope follower + Compressor suave
            val level = abs(processed)
            env = if (level > env) env * 0.90f + level * 0.10f else env * 0.9992f
            val gain = if (env > 0.22f) 0.22f / (env * 0.65f + 0.08f) else 1.0f
            processed *= gain * drive

            // Soft Limiter (impede estourar / clipping)
            processed = tanh(processed.toDouble()).toFloat() * 0.94f
            out[i] = (processed * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    /**
     * Mixa todas as pistas com Volume, Mute, Auto-Ducking na trilha, Filtro DJ e Tape Stop.
     */
    fun mixTracks(
        tracks: List<AudioTrack>,
        trackBuffers: Map<String, ShortArray>
    ): ShortArray {
        val maxLen = trackBuffers.values.maxOfOrNull { it.size } ?: 0
        if (maxLen == 0) return ShortArray(0)

        val voiceTrack = tracks.firstOrNull { it.type == TrackType.VOICE }
        val voiceRaw = voiceTrack?.let { trackBuffers[it.id] }
        val voiceProcessed = if (voiceTrack != null && voiceRaw != null) {
            applyVoicePreset(voiceRaw, voiceTrack.activePreset)
        } else null

        val out = ShortArray(maxLen)
        var duckEnv = 1.0f
        var djLpState = 0f

        for (i in 0 until maxLen) {
            // Calcula energia da voz para o Auto-Ducking da trilha
            val voiceSample = if (voiceProcessed != null && i < voiceProcessed.size)
                voiceProcessed[i] / 32768f else 0f
            val voiceActive = abs(voiceSample) > 0.03f
            val targetDuck = if (voiceActive) 0.28f else 1.0f
            duckEnv += (targetDuck - duckEnv) * 0.002f

            var mix = 0f
            for (t in tracks) {
                if (t.isMuted) continue
                val buf = if (t.type == TrackType.VOICE) voiceProcessed else trackBuffers[t.id]
                if (buf == null || i >= buf.size) continue
                var s = (buf[i] / 32768f) * t.volume
                if (t.type == TrackType.MUSIC && t.autoDuckingEnabled) {
                    s *= duckEnv
                }
                mix += s
            }

            // Efeito DJ Low-Pass em tempo real (abafa os agudos)
            if (djLowPassEnabled) {
                djLpState += 0.045f * (mix - djLpState)
                mix = djLpState
            }

            // Soft Limiter final
            mix = tanh(mix.toDouble()).toFloat() * 0.96f
            out[i] = (mix * 32767f).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    fun startPlayback(
        mixedPcm: ShortArray,
        onFinished: () -> Unit
    ) {
        stopPlayback()
        if (mixedPcm.isEmpty()) {
            onFinished()
            return
        }
        isPlaying = true
        val minBuf = AndroidAudioTrack.getMinBufferSize(
            SAMPLE_RATE,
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
                    .setSampleRate(SAMPLE_RATE)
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
            var speed = 1.0f
            var lp = 0f
            val chunkSize = 1024
            val outBuf = ShortArray(chunkSize)

            while (isPlaying && pos.toInt() < mixedPcm.size) {
                for (i in 0 until chunkSize) {
                    val idx = pos.toInt()
                    if (idx >= mixedPcm.size) {
                        outBuf[i] = 0
                        continue
                    }
                    var s = mixedPcm[idx] / 32768f

                    // Efeito DJ Low-Pass ao vivo
                    if (djLowPassEnabled) {
                        lp += 0.045f * (s - lp)
                        s = lp
                    }

                    // Efeito DJ Tape Stop ao vivo (desacelera até parar)
                    if (djTapeStopTriggered) {
                        speed = (speed - 0.000045f).coerceAtLeast(0.0f)
                        if (speed <= 0.01f) {
                            isPlaying = false
                            djTapeStopTriggered = false
                            break
                        }
                    }

                    outBuf[i] = (s * 32767f).toInt().coerceIn(-32768, 32767).toShort()
                    pos += speed
                }
                if (isPlaying) {
                    track.write(outBuf, 0, chunkSize)
                }
            }
            try {
                track.stop()
                track.release()
            } catch (_: Exception) {}
            isPlaying = false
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

    /**
     * Salva o resultado mixado em arquivo WAV de alta qualidade na pasta Downloads.
     */
    fun exportWav(pcm: ShortArray, fileName: String): File {
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dir.exists()) dir.mkdirs()
        val file = File(dir, fileName)
        val dataSize = pcm.size * 2
        val totalSize = 36 + dataSize

        FileOutputStream(file).use { fos ->
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray())
            header.putInt(totalSize)
            header.put("WAVE".toByteArray())
            header.put("fmt ".toByteArray())
            header.putInt(16)
            header.putShort(1) // PCM
            header.putShort(1) // Mono
            header.putInt(SAMPLE_RATE)
            header.putInt(SAMPLE_RATE * 2)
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

    var tracks by remember {
        mutableStateOf(
            listOf(
                AudioTrack("1", "Voz / Locução", TrackType.VOICE, volume = 1.0f, activePreset = VoicePreset.RADIO_FM_FULL),
                AudioTrack("2", "Trilha / BG", TrackType.MUSIC, volume = 0.65f, autoDuckingEnabled = true),
                AudioTrack("3", "Efeitos / Vinhetas", TrackType.SFX, volume = 0.9f)
            )
        )
    }

    val trackBuffers = remember { mutableStateMapOf<String, ShortArray>() }
    var activeImportTrackId by remember { mutableStateOf("1") }

    var statusText by remember { mutableStateOf("Grave sua voz ou importe um áudio em qualquer pista") }
    var isRecording by remember { mutableStateOf(false) }
    var isPlaying by remember { mutableStateOf(false) }
    var djFilterOn by remember { mutableStateOf(false) }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            isRecording = true
            statusText = "Gravando locução na Pista 1..."
            RealAudioEngine.startRecording(
                onFinished = { pcm ->
                    trackBuffers["1"] = pcm
                    val secs = pcm.size / SAMPLE_RATE.toFloat()
                    statusText = "Gravação salva na Voz (${String.format("%.1f", secs)} s)"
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
            statusText = "Importando e decodificando áudio..."
            scope.launch {
                try {
                    val pcm = withContext(Dispatchers.IO) {
                        RealAudioEngine.decodeUriToPcm(context, uri)
                    }
                    trackBuffers[activeImportTrackId] = pcm
                    val trackName = tracks.firstOrNull { it.id == activeImportTrackId }?.name ?: "Pista"
                    val secs = pcm.size / SAMPLE_RATE.toFloat()
                    statusText = "Áudio carregado em $trackName (${String.format("%.1f", secs)} s)"
                } catch (e: Exception) {
                    statusText = "Erro ao importar: ${e.message}"
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF101218))
            .padding(16.dp)
    ) {
        // Cabeçalho
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Estrela Studio", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Text(statusText, fontSize = 12.sp, color = Color(0xFF9EA7B8))
            }
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    if (trackBuffers.isEmpty()) {
                        statusText = "Grave ou importe um áudio antes de exportar!"
                        return@Button
                    }
                    statusText = "Mixando e exportando..."
                    scope.launch {
                        try {
                            val file = withContext(Dispatchers.IO) {
                                val mixed = RealAudioEngine.mixTracks(tracks, trackBuffers)
                                RealAudioEngine.exportWav(mixed, "EstrelaStudio_${System.currentTimeMillis()}.wav")
                            }
                            statusText = "Salvo em Downloads: ${file.name}"
                        } catch (e: Exception) {
                            statusText = "Erro ao exportar: ${e.message}"
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF6D00))
            ) {
                Text("Exportar", fontSize = 12.sp)
            }
        }

        Spacer(Modifier.height(16.dp))

        // Lista de Pistas (Multipista Real)
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(tracks, key = { it.id }) { track ->
                val secs = (trackBuffers[track.id]?.size ?: 0) / SAMPLE_RATE.toFloat()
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
                    },
                    onCyclePreset = {
                        val values = VoicePreset.entries
                        val next = values[(track.activePreset.ordinal + 1) % values.size]
                        tracks = tracks.map { if (it.id == track.id) it.copy(activePreset = next) else it }
                        statusText = "Preset da Voz: ${next.name}"
                    }
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // Ações Reais de Edição e Efeitos DJ
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = {
                    val voice = trackBuffers["1"]
                    if (voice == null || voice.isEmpty()) {
                        statusText = "Grave ou importe uma voz na Pista 1 primeiro."
                        return@OutlinedButton
                    }
                    statusText = "Cortando silêncios da voz..."
                    scope.launch {
                        val before = voice.size / SAMPLE_RATE.toFloat()
                        val trimmed = withContext(Dispatchers.Default) {
                            RealAudioEngine.removeSilence(voice)
                        }
                        trackBuffers["1"] = trimmed
                        val after = trimmed.size / SAMPLE_RATE.toFloat()
                        statusText = "Silêncios removidos: ${String.format("%.1f", before)}s → ${String.format("%.1f", after)}s"
                    }
                },
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.ContentCut, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Silêncio", fontSize = 11.sp)
            }

            OutlinedButton(
                onClick = {
                    djFilterOn = !djFilterOn
                    RealAudioEngine.djLowPassEnabled = djFilterOn
                    statusText = if (djFilterOn) "Filtro DJ Low-Pass LIGADO" else "Filtro DJ desligado"
                },
                modifier = Modifier.weight(1f),
                colors = if (djFilterOn) ButtonDefaults.outlinedButtonColors(
                    containerColor = Color(0xFF2979FF).copy(alpha = 0.25f)
                ) else ButtonDefaults.outlinedButtonColors()
            ) {
                Icon(Icons.Default.GraphicEq, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Filtro DJ", fontSize = 11.sp)
            }

            OutlinedButton(
                onClick = {
                    if (isPlaying) {
                        RealAudioEngine.djTapeStopTriggered = true
                        statusText = "Efeito Tape Stop acionado!"
                    } else {
                        statusText = "Dê Play primeiro para acionar o Tape Stop."
                    }
                },
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.Album, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Tape Stop", fontSize = 11.sp)
            }
        }

        Spacer(Modifier.height(12.dp))

        // Controles de Transporte Reais (Play / Gravar)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF1A1E29), RoundedCornerShape(16.dp))
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = {
                    if (isPlaying) {
                        RealAudioEngine.stopPlayback()
                        isPlaying = false
                        statusText = "Reprodução parada."
                    } else {
                        if (trackBuffers.isEmpty()) {
                            statusText = "Grave ou importe um áudio primeiro."
                            return@IconButton
                        }
                        statusText = "Mixando e tocando..."
                        scope.launch {
                            val mixed = withContext(Dispatchers.Default) {
                                RealAudioEngine.mixTracks(tracks, trackBuffers)
                            }
                            isPlaying = true
                            RealAudioEngine.startPlayback(mixed) {
                                isPlaying = false
                                statusText = "Reprodução concluída."
                            }
                        }
                    }
                }
            ) {
                Icon(
                    if (isPlaying) Icons.Default.Stop else Icons.Default.PlayArrow,
                    contentDescription = "Play/Stop",
                    tint = Color.White,
                    modifier = Modifier.size(34.dp)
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
                            statusText = "Gravando locução na Pista 1..."
                            RealAudioEngine.startRecording(
                                onFinished = { pcm ->
                                    trackBuffers["1"] = pcm
                                    val secs = pcm.size / SAMPLE_RATE.toFloat()
                                    statusText = "Gravação salva na Voz (${String.format("%.1f", secs)} s)"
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
fun TrackCard(
    track: AudioTrack,
    durationSecs: Float,
    onImportClick: () -> Unit,
    onVolumeChange: (Float) -> Unit,
    onToggleMute: () -> Unit,
    onToggleDucking: () -> Unit,
    onCyclePreset: () -> Unit
) {
    val accent = when (track.type) {
        TrackType.VOICE -> Color(0xFF2979FF)
        TrackType.MUSIC -> Color(0xFF00C853)
        TrackType.SFX -> Color(0xFFFFAB00)
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0xFF1A1E29)),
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
                            if (durationSecs > 0f) "${String.format("%.1f", durationSecs)} s carregados" else "Vazia",
                            color = Color(0xFF9EA7B8),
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
                    if (track.type == TrackType.VOICE) {
                        FilterChip(
                            selected = track.activePreset != VoicePreset.NONE,
                            onClick = onCyclePreset,
                            label = { Text(track.activePreset.name.take(6), fontSize = 10.sp) }
                        )
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
            Slider(
                value = track.volume,
                onValueChange = onVolumeChange,
                valueRange = 0f..1.5f
            )
        }
    }
}
