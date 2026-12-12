// SPDX-License-Identifier: AGPL-3.0-or-later
package org.pingme.app.chat.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The plain speech sound a voice note is sent to Groq as. */
class SpeechWavTest {
    private fun pcm(vararg samples: Int): ByteArray {
        val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        samples.forEach { bytes.putShort(it.toShort()) }
        return bytes.array()
    }

    private fun samplesOf(wav: ByteArray): List<Int> {
        val data = ByteBuffer.wrap(wav, SpeechWav.HEAD_BYTES, wav.size - SpeechWav.HEAD_BYTES)
        val shorts = data.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        return List(shorts.remaining()) { shorts.get().toInt() }
    }

    @Test
    fun theHeadingNamesOneChannelOfSixteenBitSoundAndItsLength() {
        val speech = SpeechWav(rate = 8_000, channels = 1)
        speech.add(pcm(1, 2, 3))
        val head = ByteBuffer.wrap(speech.bytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(speech.bytes(), 0, 4))
        assertEquals("WAVE", String(speech.bytes(), 8, 4))
        assertEquals(36 + 6, head.getInt(4))
        assertEquals(1, head.getShort(22).toInt())
        assertEquals(8_000, head.getInt(24))
        assertEquals(16_000, head.getInt(28))
        assertEquals(16, head.getShort(34).toInt())
        assertEquals(6, head.getInt(40))
        assertEquals(listOf(1, 2, 3), samplesOf(speech.bytes()))
    }

    @Test
    fun twoChannelsAtThreeTimesTheRateFoldToOneAtSixteenThousand() {
        val speech = SpeechWav(rate = 48_000, channels = 2)
        // Six frames of left and right: each kept sample is the average of three frames.
        speech.add(pcm(100, 300, 200, 400, 300, 500, -100, -300, -200, -400, -300, -500))
        assertEquals(16_000, speech.speechRate)
        assertEquals(listOf(300, -300), samplesOf(speech.bytes()))
    }

    @Test
    fun soundThatArrivesSplitMidSampleIsPutBackTogether() {
        val whole = pcm(1000, -2000, 3000, -4000)
        val speech = SpeechWav(rate = 16_000, channels = 1)
        speech.add(whole.copyOfRange(0, 3))
        speech.add(whole.copyOfRange(3, 8))
        assertEquals(listOf(1000, -2000, 3000, -4000), samplesOf(speech.bytes()))
    }

    @Test
    fun aRateThatDoesNotDivideEvenlyStillComesOutTheRightLength() {
        val speech = SpeechWav(rate = 44_100, channels = 1)
        speech.add(ByteArray(44_100 * 2))
        assertEquals(16_000, samplesOf(speech.bytes()).size)
        assertEquals(1000L, speech.millis)
    }

    @Test
    fun whatComesAfterTheMostGroqTakesIsLeftOut() {
        val speech = SpeechWav(rate = 16_000, channels = 1, most = 8)
        speech.add(pcm(1, 2, 3, 4, 5, 6))
        assertTrue(speech.full)
        assertEquals(listOf(1, 2, 3, 4), samplesOf(speech.bytes()))
    }
}
