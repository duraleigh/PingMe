// SPDX-License-Identifier: AGPL-3.0-or-later
package org.pingme.app.chat.voice

import android.content.Context
import org.pingme.core.store.SettingsRepository
import java.io.File

/** Hears [words] in every note instead of decoding it and asking Groq, which tests do not reach. */
class FakeTranscriber(
    context: Context,
    settings: SettingsRepository,
) : VoiceTranscriber(context, settings, GroqTranscriber()) {
    var words: String = "See you at seven"

    /** What goes wrong instead of an answer, when set. */
    var trouble: Exception? = null
    var heard = 0
    val keys = mutableListOf<String>()

    override suspend fun words(
        file: File,
        groqKey: String,
    ): String {
        heard++
        keys += groqKey
        trouble?.let { throw it }
        return words
    }
}
