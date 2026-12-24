// SPDX-License-Identifier: AGPL-3.0-or-later
package org.pingme.app.chat.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.pingme.core.connector.Diag
import kotlin.time.Clock

/** Where the composer's microphone is (UI_DESIGN.md 5.6). */
sealed interface MicState {
    data object Idle : MicState

    /**
     * Recording. [locked] means hands-free, waiting for send or delete; [levels] is the live
     * waveform, newest last. While [paused], [soFar] is what has been recorded, to play back.
     */
    data class Recording(
        val elapsedMs: Long = 0,
        val levels: List<Float> = emptyList(),
        val locked: Boolean = false,
        val paused: Boolean = false,
        val soFar: String? = null,
    ) : MicState
}

/**
 * Voice notes (UI_DESIGN.md 5.6): tap the mic to record hands-free, with pause, play back, and
 * resume; or hold it to record, slide left to cancel, slide up to lock, let go to send.
 * [onRecorded] hears each finished voice note.
 */
class VoiceNotes(
    private val scope: CoroutineScope,
    private val recorder: VoiceRecorder,
    private val clock: Clock,
    /** True where voice notes go as MMS, so they record at a lower quality to fit the carrier's limit. */
    private val compact: () -> Boolean,
    /**
     * True while this chat's window is showing. A chat that is not showing can neither start a
     * recording nor send one, whatever asks it to (owner, 2026-12-14: a chat in a window left
     * behind sent a voice note meant for the chat in front).
     */
    private val showing: () -> Boolean = { true },
    private val onRecorded: (Recording) -> Unit,
) {
    private val mic = MutableStateFlow<MicState>(MicState.Idle)
    private val asked = MutableStateFlow(false)
    private var ticker: Job? = null

    // Time recorded before the stretch now going, and when that stretch began.
    private var before = 0L
    private var since = 0L

    val state: StateFlow<MicState> = mic.asStateFlow()

    /** True while "Voice reply" waits for the composer to check the microphone permission and start. */
    val lockedRequest: StateFlow<Boolean> = asked.asStateFlow()

    /** "Voice reply": the composer starts a locked recording as soon as it may use the microphone. */
    fun requestLocked() {
        asked.value = true
    }

    fun clearRequest() {
        asked.value = false
    }

    /** Starts recording, held or already locked (the "Voice reply" action); false if the mic would not open. */
    fun start(locked: Boolean = false): Boolean {
        if (!showing()) {
            Diag.note(TAG, "A chat that is not showing was asked to record: refused")
            return false
        }
        if (mine()) return true
        if (!recorder.start(now(), compact())) return false
        recorder.claim(this)
        before = 0
        mic.value = MicState.Recording(locked = locked)
        tick()
        return true
    }

    /** Hands-free only: stops for a while, keeping what is recorded so far to play back. */
    fun pause() {
        val state = mic.value as? MicState.Recording ?: return
        if (!state.locked || state.paused) return
        if (!mine()) return stopTicking()
        stopTicker()
        val at = now()
        val soFar = recorder.pause(at)
        before += at - since
        mic.value = state.copy(elapsedMs = before, paused = true, soFar = soFar?.path)
    }

    /** Goes on recording after [pause]. */
    fun resume() {
        val state = mic.value as? MicState.Recording ?: return
        if (!state.paused) return
        if (!mine()) return stopTicking()
        if (!recorder.resume(now())) return
        mic.value = state.copy(paused = false, soFar = null)
        tick()
    }

    private fun tick() {
        since = now()
        ticker =
            scope.launch {
                while (isActive) {
                    delay(SAMPLE_MS)
                    // Another chat has taken the recorder: this one's recording is over.
                    if (!recorder.heldBy(this@VoiceNotes)) {
                        ticker = null
                        mic.value = MicState.Idle
                        return@launch
                    }
                    mic.update { state ->
                        if (state !is MicState.Recording || state.paused) return@update state
                        state.copy(
                            elapsedMs = before + now() - since,
                            levels = (state.levels + recorder.level()).takeLast(LIVE_BARS),
                        )
                    }
                }
            }
    }

    fun lock() = mic.update { if (it is MicState.Recording) it.copy(locked = true) else it }

    /** Sends what was recorded; false when it was too short to keep. */
    fun send(): Boolean {
        if (mic.value !is MicState.Recording) return false
        if (!recorder.heldBy(this)) {
            Diag.note(TAG, "Asked to send a recording another chat holds: nothing sent")
            stopTicking()
            return false
        }
        if (!showing()) {
            // Still recording, and still this chat's: it can be sent once the chat is back in front.
            Diag.note(TAG, "A chat that is not showing was asked to send its recording: refused")
            return true
        }
        stopTicking()
        val made = recorder.finish(now())
        recorder.release(this)
        made?.let(onRecorded)
        return made != null
    }

    fun cancel() {
        if (mic.value !is MicState.Recording) return
        stopTicking()
        // Another chat's recording is not this one's to throw away.
        if (!recorder.heldBy(this)) return
        recorder.cancel()
        recorder.release(this)
    }

    // Recording, and the recorder has not been taken by another chat since.
    private fun mine() = mic.value is MicState.Recording && recorder.heldBy(this)

    private fun stopTicking() {
        stopTicker()
        mic.value = MicState.Idle
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }

    private fun now() = clock.now().toEpochMilliseconds()

    companion object {
        const val SAMPLE_MS = 100L
        private const val TAG = "PingMeRecorder"

        /** How many bars the live waveform keeps. */
        const val LIVE_BARS = 40
    }
}
