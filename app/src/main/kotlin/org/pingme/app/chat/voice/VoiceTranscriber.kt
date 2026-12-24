// SPDX-License-Identifier: AGPL-3.0-or-later
package org.pingme.app.chat.voice

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.pingme.core.connector.Diag
import org.pingme.core.store.SettingsRepository
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import javax.inject.Inject

/** A voice note's words, or why there are none. */
sealed interface Transcript {
    data object Working : Transcript

    data class Text(
        val text: String,
    ) : Transcript

    /** There is no Groq key in Settings to send the note with. */
    data object NoKey : Transcript

    /** Groq listened and heard no words. */
    data object Failed : Transcript

    /** The note could not be read or Groq could not be reached; the next opening tries again. */
    data object Trouble : Transcript
}

/**
 * Writes out voice notes through Groq with the owner's own key (owner, 2026-11-27: "Yes, use
 * Groq"; UI_DESIGN.md 5.6). Android's on-device recogniser, used until then, hears nothing on
 * the owner's phone, so every note read "Couldn't make out the words." Each note is decoded
 * to plain speech sound, sent once, and its words kept on the phone; a note is never sent a
 * second time. Nothing is sent unless "Write out voice notes" is on and a key is entered.
 */
open class VoiceTranscriber
    @Inject
    constructor(
        @param:ApplicationContext private val context: Context,
        private val settings: SettingsRepository,
        private val groq: GroqTranscriber,
    ) {
        private val dir = File(context.filesDir, "transcripts")

        // One note at a time, so a chat full of voice notes does not run into Groq's rate limit.
        private val oneAtATime = Mutex()

        /** The note's words, from the saved copy when there is one. */
        suspend fun transcript(
            key: String,
            file: File,
        ): Transcript {
            val saved = File(dir, name(key))
            val kept = withContext(Dispatchers.IO) { saved.takeIf { it.exists() }?.readText() }
            if (kept != null) return Transcript.Text(kept)
            val groqKey =
                settings.app
                    .first()
                    .media.groqKey
                    .trim()
            if (groqKey.isBlank()) return Transcript.NoKey
            return oneAtATime.withLock { ask(saved, file, groqKey) }
        }

        private suspend fun ask(
            saved: File,
            file: File,
            groqKey: String,
        ): Transcript =
            try {
                val text = words(file, groqKey).trim()
                Diag.note(
                    TAG,
                    "A voice note of ${file.length()} bytes came back from Groq as ${text.length} characters",
                )
                if (text.isBlank()) Transcript.Failed else keep(saved, text)
            } catch (e: CancellationException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                Diag.note(TAG, "A voice note of ${file.length()} bytes could not be written out: $e")
                Transcript.Trouble
            }

        private suspend fun keep(
            saved: File,
            text: String,
        ): Transcript =
            withContext(Dispatchers.IO) {
                dir.mkdirs()
                saved.writeText(text)
                Transcript.Text(text)
            }

        /** What Groq hears in [file]; throws with the reason when the note cannot be read or sent. */
        protected open suspend fun words(
            file: File,
            groqKey: String,
        ): String {
            val speech = withContext(Dispatchers.IO) { speechOf(file) }
            return try {
                groq.transcribe(speech, groqKey)
            } finally {
                speech.delete()
            }
        }

        // Voice notes arrive in whatever each network records in (AMR, Opus, AAC); Groq takes
        // only some of those, so every note is decoded and sent as the same plain WAV.
        private fun speechOf(source: File): File {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(source.path)
                val track =
                    (0 until extractor.trackCount).firstOrNull {
                        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                    } ?: throw IOException("there is no sound in the file")
                extractor.selectTrack(track)
                val format = extractor.getTrackFormat(track)
                val codec = MediaCodec.createDecoderByType(requireNotNull(format.getString(MediaFormat.KEY_MIME)))
                try {
                    codec.configure(format, null, null, 0)
                    codec.start()
                    val speech = pump(extractor, codec)
                    if (speech.full) Diag.note(TAG, "A voice note is longer than Groq takes; its first part is sent")
                    return File(context.cacheDir, "voice-words-${System.nanoTime()}.wav").apply {
                        writeBytes(speech.bytes())
                    }
                } finally {
                    codec.release()
                }
            } finally {
                extractor.release()
            }
        }

        private fun pump(
            extractor: MediaExtractor,
            codec: MediaCodec,
        ): SpeechWav {
            val info = MediaCodec.BufferInfo()
            val giveUpAt = System.nanoTime() + DECODE_LIMIT_NS
            var speech: SpeechWav? = null
            var fed = false
            while (true) {
                if (System.nanoTime() > giveUpAt) throw IOException("reading the sound took too long")
                if (!fed) fed = feed(extractor, codec)
                val slot = codec.dequeueOutputBuffer(info, WAIT_US)
                if (slot < 0) continue
                // The decoder names its real rate and channels once it has started giving sound.
                val made =
                    speech ?: SpeechWav(codec.outputFormat.rate(), codec.outputFormat.channels()).also { speech = it }
                val bytes = ByteArray(info.size)
                requireNotNull(codec.getOutputBuffer(slot)).apply { position(info.offset) }.get(bytes)
                made.add(bytes)
                codec.releaseOutputBuffer(slot, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0 || made.full) return made
            }
        }

        // Hands the decoder the next piece of the note; true once the note has run out.
        private fun feed(
            extractor: MediaExtractor,
            codec: MediaCodec,
        ): Boolean {
            val slot = codec.dequeueInputBuffer(WAIT_US)
            if (slot < 0) return false
            val size = extractor.readSampleData(requireNotNull(codec.getInputBuffer(slot)), 0)
            if (size < 0) {
                codec.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                return true
            }
            codec.queueInputBuffer(slot, 0, size, extractor.sampleTime, 0)
            extractor.advance()
            return false
        }

        private fun MediaFormat.rate() = getInteger(MediaFormat.KEY_SAMPLE_RATE)

        private fun MediaFormat.channels() = getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        private fun name(key: String) =
            MessageDigest
                .getInstance("SHA-256")
                .digest(key.toByteArray())
                .joinToString("") { "%02x".format(it) } + ".txt"

        private companion object {
            const val TAG = "PingMeVoiceWords"
            const val WAIT_US = 10_000L
            const val DECODE_LIMIT_NS = 60_000_000_000L
        }
    }
