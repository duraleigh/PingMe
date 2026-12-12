// SPDX-License-Identifier: AGPL-3.0-or-later
package org.pingme.app.share

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** What another app handed PingMe through Android's share sheet: some text, some files, or both. */
data class SharePayload(
    val text: String,
    val uris: List<Uri>,
    /** The chat picked by tapping its face in Android's own share pop-up. */
    val chatKey: String? = null,
    /**
     * Messages being forwarded, oldest first: Forward opens this same picker, as in Google Messages
     * (owner, 2026-11-04, from his phone), and the messages go with their own files.
     */
    val forwarding: List<org.pingme.core.model.MessageId> = emptyList(),
    /** How many files the forwarded messages carry, for the line above the box. */
    val forwardedFiles: Int = 0,
)

/**
 * Carries a share from the activity's intent to the picker screen (owner, Gate G3: PingMe in
 * the share menu). The activity hands the intent here; the navigation host opens the picker
 * and takes the request down once the picker has it.
 */
@Singleton
class ShareRequests
    @Inject
    constructor() {
        private val wanted = MutableStateFlow<SharePayload?>(null)

        /** The share waiting for a picker, until one has taken it. */
        val requested: StateFlow<SharePayload?> = wanted.asStateFlow()

        /** The last share taken by a picker, which the picker screen reads. */
        var current: SharePayload? = null
            private set

        /** Reads a share out of an activity's intent, if it is one. */
        fun fromIntent(intent: Intent?) {
            payloadOf(intent)?.let { wanted.value = it }
        }

        /** The picker has the share: nothing else needs to open for it. */
        fun take(): SharePayload? {
            val payload = wanted.value ?: return current
            current = payload
            wanted.value = null
            return payload
        }

        fun finish() {
            current = null
        }

        /** Forward: the picker opens with the messages' words in the box and their files to follow. */
        fun forward(messages: List<org.pingme.core.model.Message>) {
            val ordered = messages.sortedBy { it.sentAt }
            if (ordered.isEmpty()) return
            wanted.value =
                SharePayload(
                    text = ordered.mapNotNull { it.body?.takeIf(String::isNotBlank) }.joinToString("\n"),
                    uris = emptyList(),
                    forwarding = ordered.map { it.id },
                    forwardedFiles = ordered.sumOf { it.attachments.size },
                )
        }

        companion object {
            /**
             * What a share carries. Apps hand things over in more than one way, and each is read
             * (owner, 2026-12-11: "add support for every thing that its possible to share"): the
             * files as one stream or a list of them, under either action, else the ones on the
             * intent's clip; the words as plain or styled text or a list of texts, else the
             * clip's text, else the subject line.
             */
            fun payloadOf(intent: Intent?): SharePayload? {
                val action = intent?.action ?: return null
                if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return null
                val clip = intent.clipItems()
                val uris = (intent.streams() + listOfNotNull(intent.stream())).ifEmpty { clip.mapNotNull { it.uri } }
                val text =
                    sequenceOf(
                        { intent.words() },
                        { clip.mapNotNull { it.text?.toString()?.takeIf(String::isNotBlank) }.joinToString("\n") },
                        { intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty() },
                    ).map { it() }.firstOrNull { it.isNotBlank() }.orEmpty()
                if (text.isBlank() && uris.isEmpty()) return null
                return SharePayload(text, uris.distinct(), intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID))
            }

            // Styled text (a SpannableString) is not a String, so getStringExtra gives nothing for it.
            private fun Intent.words(): String =
                getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                    ?: getCharSequenceArrayListExtra(Intent.EXTRA_TEXT)?.joinToString("\n")
                    ?: ""

            private fun Intent.clipItems(): List<ClipData.Item> =
                clipData?.let { clip -> (0 until clip.itemCount).map(clip::getItemAt) }.orEmpty()

            // Each reader gives nothing when the extra is the other shape (one stream or a list).
            private fun Intent.stream(): Uri? =
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                    }
                }.getOrNull()

            private fun Intent.streams(): List<Uri> =
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                    }
                }.getOrNull().orEmpty().filterNotNull()
        }
    }
