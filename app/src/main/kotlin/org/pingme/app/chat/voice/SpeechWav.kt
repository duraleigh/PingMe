// SPDX-License-Identifier: AGPL-3.0-or-later
package org.pingme.app.chat.voice

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * A voice note as plain speech sound for Groq: decoded 16-bit sound of any rate and any number
 * of channels, folded as it arrives into one channel at no more than 16 kHz, then given back
 * as a WAV file. Speech needs no more than that, and it keeps what is sent small (about 2 MB
 * a minute) whatever the note was recorded in.
 */
internal class SpeechWav(
    private val rate: Int,
    private val channels: Int,
    private val most: Int = MOST_BYTES,
) {
    /** The rate the speech is kept at. */
    val speechRate = min(rate, SPEECH_RATE)

    private val sound = ByteArrayOutputStream()
    private val frame = channels * SAMPLE_BYTES
    private var left = ByteArray(0)
    private var sum = 0L
    private var counted = 0
    private var phase = 0

    /** True once the sound is as long as Groq takes; what comes after is left out. */
    val full: Boolean get() = sound.size() >= most

    /** How long the kept speech is. */
    val millis: Long get() = sound.size().toLong() * MILLIS / (speechRate * SAMPLE_BYTES)

    /** More decoded sound: 16-bit little-endian samples, the channels one after another. */
    fun add(bytes: ByteArray) {
        val all = if (left.isEmpty()) bytes else left + bytes
        val whole = all.size - all.size % frame
        val samples = ByteBuffer.wrap(all, 0, whole).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        while (samples.remaining() >= channels && !full) {
            var together = 0
            repeat(channels) { together += samples.get() }
            hear(together / channels)
        }
        left = all.copyOfRange(whole, all.size)
    }

    // Averages the samples that fall into each kept one, so higher rates fold down evenly.
    private fun hear(sample: Int) {
        sum += sample
        counted++
        phase += speechRate
        if (phase < rate) return
        phase -= rate
        val kept = (sum / counted).toInt()
        sound.write(kept and BYTE)
        sound.write((kept shr BYTE_BITS) and BYTE)
        sum = 0
        counted = 0
    }

    /** The WAV file's bytes: its 44-byte heading, then the speech. */
    fun bytes(): ByteArray {
        val data = sound.toByteArray()
        val head = ByteBuffer.allocate(HEAD_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        head.put("RIFF".toByteArray()).putInt(HEAD_BYTES - RIFF_SKIP + data.size).put("WAVE".toByteArray())
        head
            .put("fmt ".toByteArray())
            .putInt(FORMAT_BYTES)
            .putShort(PCM)
            .putShort(1)
        head.putInt(speechRate).putInt(speechRate * SAMPLE_BYTES)
        head.putShort(SAMPLE_BYTES.toShort()).putShort((SAMPLE_BYTES * BYTE_BITS).toShort())
        head.put("data".toByteArray()).putInt(data.size)
        return head.array() + data
    }

    companion object {
        const val SPEECH_RATE = 16_000
        const val HEAD_BYTES = 44

        /** Under Groq's 25 MB limit for one file: about 13 minutes of speech. */
        const val MOST_BYTES = 24 * 1024 * 1024
        private const val SAMPLE_BYTES = 2
        private const val RIFF_SKIP = 8
        private const val FORMAT_BYTES = 16
        private const val PCM: Short = 1
        private const val BYTE = 0xFF
        private const val BYTE_BITS = 8
        private const val MILLIS = 1000L
    }
}
