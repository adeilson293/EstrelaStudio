package com.estrela.studio.data

data class AudioProject(
    val id: String,
    val name: String,
    val bpm: Int = 120,
    val targetLufs: Float = -14.0f,
    val tracks: List<AudioTrack> = emptyList()
)

data class AudioTrack(
    val id: String,
    val name: String,
    val type: TrackType,
    val volume: Float = 1.0f,
    val pan: Float = 0.0f,
    val isMuted: Boolean = false,
    val isSolo: Boolean = false,
    val autoDuckingEnabled: Boolean = false,
    val activePreset: VoicePreset = VoicePreset.NONE,
    val clips: List<AudioClip> = emptyList()
)

data class AudioClip(
    val id: String,
    val filePath: String,
    val startTimeMs: Long,
    val trimStartMs: Long,
    val trimEndMs: Long,
    val fadeInMs: Long = 10L,
    val fadeOutMs: Long = 10L
)

enum class TrackType { VOICE, MUSIC, SFX }

enum class VoicePreset {
    NONE,
    NATURAL_CLEAN,
    RADIO_FM_FULL,
    COMMERCIAL_IMPACT
}
