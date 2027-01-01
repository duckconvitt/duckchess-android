package com.duckchess.live.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.duckchess.live.chess.ChessPosition
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin

/**
 * Zero-asset synthesized wooden chess sound player matching Desktop `app/desktop/sounds.py`.
 */
object MoveSoundPlayer {
    enum class SoundKind {
        MOVE,
        CAPTURE,
        CASTLE,
        CHECK,
        GAME_END
    }

    private const val SAMPLE_RATE = 22050

    private val audioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "duckchess-sound").apply { isDaemon = true }
    }

    private val pcmBank: Map<SoundKind, ShortArray> by lazy {
        mapOf(
            SoundKind.MOVE to synthPcm(listOf(Triple(210.0, 0.055, 0.38))),
            SoundKind.CAPTURE to synthPcm(
                listOf(
                    Triple(320.0, 0.045, 0.50),
                    Triple(150.0, 0.055, 0.35)
                )
            ),
            SoundKind.CASTLE to synthPcm(
                listOf(
                    Triple(220.0, 0.045, 0.36),
                    Triple(260.0, 0.055, 0.36)
                )
            ),
            SoundKind.CHECK to synthPcm(
                listOf(
                    Triple(520.0, 0.075, 0.44),
                    Triple(660.0, 0.090, 0.40)
                )
            ),
            SoundKind.GAME_END to synthPcm(
                listOf(
                    Triple(440.0, 0.090, 0.36),
                    Triple(554.37, 0.090, 0.36),
                    Triple(659.25, 0.160, 0.40)
                )
            )
        )
    }

    fun classifyMoveSound(
        before: ChessPosition,
        move: ChessPosition.Move,
        after: ChessPosition
    ): SoundKind {
        if (after.isGameOver()) return SoundKind.GAME_END
        if (after.isInCheck()) return SoundKind.CHECK
        if (before.isCapture(move)) return SoundKind.CAPTURE
        val piece = before.pieceAt(move.from).lowercaseChar()
        if (piece == 'k' && abs((move.to and 7) - (move.from and 7)) == 2) {
            return SoundKind.CASTLE
        }
        return SoundKind.MOVE
    }

    fun play(kind: SoundKind, enabled: Boolean = true) {
        if (!enabled) return
        audioExecutor.execute {
            try {
                val samples = pcmBank[kind] ?: return@execute
                val byteLen = samples.size * 2
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(byteLen.coerceAtLeast(1024))
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()

                try {
                    track.write(samples, 0, samples.size)
                    track.play()
                    val durationMs = ((samples.size * 1000L) / SAMPLE_RATE) + 45L
                    Thread.sleep(durationMs)
                } finally {
                    try {
                        track.stop()
                    } catch (_: Throwable) {
                    }
                    try {
                        track.release()
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: Throwable) {
            }
        }
    }

    internal fun synthPcm(tones: List<Triple<Double, Double, Double>>): ShortArray {
        val totalSamples = tones.sumOf { maxOf(1, (SAMPLE_RATE * it.second).toInt()) }
        val out = ShortArray(totalSamples)
        var cursor = 0
        for ((freq, durationS, gain) in tones) {
            val count = maxOf(1, (SAMPLE_RATE * durationS).toInt())
            val decayRate = 18.0 / maxOf(0.03, durationS)
            for (i in 0 until count) {
                val t = i.toDouble() / SAMPLE_RATE
                val env = exp(-t * decayRate)
                val wave = 0.78 * sin(2.0 * Math.PI * freq * t) +
                    0.22 * sin(4.0 * Math.PI * freq * t)
                val sample = (32767.0 * gain * env * wave).toInt().coerceIn(-32767, 32767)
                out[cursor++] = sample.toShort()
            }
        }
        return out
    }
}
