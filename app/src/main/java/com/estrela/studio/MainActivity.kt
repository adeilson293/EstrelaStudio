package com.estrela.studio

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import androidx.compose.ui.Modifier in
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.estrela.studio.data.*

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

@Composable
fun EstrelaStudioApp() {
    var tracks by remember {
        mutableStateOf(
            listOf(
                AudioTrack("1", "Voz / Locução", TrackType.VOICE, volume = 1.0f, activePreset = VoicePreset.RADIO_FM_FULL),
                AudioTrack("2", "Trilha / BG", TrackType.MUSIC, volume = 0.65f, autoDuckingEnabled = true),
                AudioTrack("3", "Efeitos / Vinhetas", TrackType.SFX, volume = 0.9f)
            )
        )
    }
    var statusText by remember { mutableStateOf("Pronto para gravar ou importar áudio") }
    var isPlaying by remember { mutableStateOf(false) }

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
            Column {
                Text("Estrela Studio", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White)
                Text(statusText, fontSize = 12.sp, color = Color(0xFF9EA7B8))
            }
            Button(
                onClick = { statusText = "Exportação MP3 320 kbps gratuita selecionada" },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF6D00))
            ) {
                Text("Exportar MP3", fontSize = 12.sp)
            }
        }

        Spacer(Modifier.height(16.dp))

        // Lista de Pistas (Multipista)
        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(tracks, key = { it.id }) { track ->
                TrackCard(
                    track = track,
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
                        statusText = "Preset da ${track.name}: ${next.name}"
                    }
                )
            }
        }

        Spacer(Modifier.height(12.dp))

        // Barra de Ações Rápidas (Voz & DJ FX)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = { statusText = "Detector de silêncio pronto (-38 dB / 350 ms)" },
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.ContentCut, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Silêncio", fontSize = 12.sp)
            }
            OutlinedButton(
                onClick = { statusText = "Efeito DJ: Low-Pass Filter ativado" },
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.GraphicEq, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Filtro DJ", fontSize = 12.sp)
            }
            OutlinedButton(
                onClick = { statusText = "Efeito DJ: Tape Stop pronto" },
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.Album, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Tape Stop", fontSize = 12.sp)
            }
        }

        Spacer(Modifier.height(12.dp))

        // Controles de Transporte (Play / Gravar)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF1A1E29), RoundedCornerShape(16.dp))
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { isPlaying = !isPlaying }) {
                Icon(
                    if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = "Play/Pause",
                    tint = Color.White,
                    modifier = Modifier.size(32.dp)
                )
            }
            Button(
                onClick = { statusText = "Gravação de locução (próxima etapa: AudioRecord)" },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD50000))
            ) {
                Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Gravar")
            }
        }
    }
}

@Composable
fun TrackCard(
    track: AudioTrack,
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
                    Text(track.name, color = Color.White, fontWeight = FontWeight.SemiBold)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = track.isMuted,
                        onClick = onToggleMute,
                        label = { Text(if (track.isMuted) "MUTE" else "ON", fontSize = 11.sp) }
                    )
                    if (track.type == TrackType.MUSIC) {
                        FilterChip(
                            selected = track.autoDuckingEnabled,
                            onClick = onToggleDucking,
                            label = { Text("DUCK", fontSize = 11.sp) }
                        )
                    }
                    if (track.type == TrackType.VOICE) {
                        FilterChip(
                            selected = track.activePreset != VoicePreset.NONE,
                            onClick = onCyclePreset,
                            label = { Text(track.activePreset.name.take(8), fontSize = 11.sp) }
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Slider(
                value = track.volume,
                onValueChange = onVolumeChange,
                valueRange = 0f..1.5f
            )
        }
    }
}
