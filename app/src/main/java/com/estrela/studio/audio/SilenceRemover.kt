package com.estrela.studio.audio

import kotlin.math.abs
import kotlin.math.log10

data class TimeRange(val startMs: Long, val endMs: Long)

object SilenceRemover {

    fun detectSpeechRanges(
        samples: ShortArray,
        sampleRate: Int,
        thresholdDb: Float = -38f,
        minSilenceDurationMs: Long = 350L,
        paddingBeforeMs: Long = 50L,
        paddingAfterMs: Long = 80L
    ): List<TimeRange> {
        val windowSize = (sampleRate * 0.02f).toInt()
        val minSilenceWindows = (minSilenceDurationMs / 20L).toInt()
        val speechRanges = mutableListOf<TimeRange>()

        var inSpeech = false
        var speechStartWindow = 0
        var silenceCounter = 0

        val totalWindows = samples.size / windowSize

        for (w in 0 until totalWindows) {
            val offset = w * windowSize
            var peak = 0
            for (i in offset until offset + windowSize) {
                val amp = abs(samples[i].toInt())
                if (amp > peak) peak = amp
            }

            val db = if (peak > 0) 20f * log10(peak / 32767f) else -100f
            val isLoud = db >= thresholdDb

            if (isLoud) {
                if (!inSpeech) {
                    inSpeech = true
                    speechStartWindow = w
                }
                silenceCounter = 0
            } else if (inSpeech) {
                silenceCounter++
                if (silenceCounter >= minSilenceWindows) {
                    val endWindow = w - silenceCounter + 1
                    val rawStartMs = speechStartWindow * 20L
                    val rawEndMs = endWindow * 20L
                    val paddedStart = (rawStartMs - paddingBeforeMs).coerceAtLeast(0L)
                    val paddedEnd = (rawEndMs + paddingAfterMs)
                        .coerceAtMost((samples.size * 1000L) / sampleRate)

                    speechRanges.add(TimeRange(paddedStart, paddedEnd))
                    inSpeech = false
                    silenceCounter = 0
                }
            }
        }

        if (inSpeech) {
            val rawStartMs = speechStartWindow * 20L
            val totalMs = (samples.size * 1000L) / sampleRate
            val paddedStart = (rawStartMs - paddingBeforeMs).coerceAtLeast(0L)
            speechRanges.add(TimeRange(paddedStart, totalMs))
        }

        return speechRanges
    }
}
