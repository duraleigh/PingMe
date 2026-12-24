// SPDX-License-Identifier: AGPL-3.0-or-later
package org.pingme.app.inbox

import androidx.annotation.StringRes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.pingme.app.R
import org.pingme.core.model.Chat
import org.pingme.core.model.ChatFolder
import org.pingme.core.model.ChatId
import org.pingme.core.service.ChatActions
import org.pingme.core.ui.theme.SwipeAction

/** Something a swipe or the action sheet does to a chat (UI_DESIGN.md 3.1). */
enum class ChatAction { PIN, READ, MUTE, ARCHIVE, LOW_PRIORITY, OBSCURE, MOVE_FOLDER, BLOCK, DELETE }

/** How a chat can be blocked from its row: plainly, or with the choice to report it as spam too. */
enum class BlockChoice { BLOCK, BLOCK_OR_REPORT }

/** What the press-and-hold sheet needs for Block: whether a row has it, and the doing of it. */
class BlockCalls(
    val choice: (ChatRow) -> BlockChoice? = { null },
    val block: (ChatRow, Boolean) -> Unit = { _, _ -> },
)

/** What the selection bar does to every selected chat at once (owner, Gate G3). */
enum class BulkAction { READ, UNREAD, MUTE, ARCHIVE, LOW_PRIORITY, MERGE, MOVE_GENERAL, DELETE }

/** A snackbar to show, with what Undo does (if anything) and what happens when it goes away. */
class InboxMessage(
    @param:StringRes val text: Int,
    val chatTitle: String?,
    val undo: (() -> Unit)? = null,
    val onGone: () -> Unit = {},
    /** Words that are not a resource: a network's or the merge's own reason. */
    val plain: String? = null,
)

/**
 * What swipes and the action sheet do, shared by the inbox and the other chat lists. Every
 * action toggles (pin or unpin, archive or unarchive, ...). Leaving the list offers Undo;
 * a delete waits until the Undo snackbar has gone.
 */
class RowActions(
    private val scope: CoroutineScope,
    private val actions: ChatActions,
    private val merges: org.pingme.core.service.merge.Merges? = null,
) {
    private val pending = MutableStateFlow<Set<ChatId>>(emptySet())

    /** Chats deleted from the list but still waiting out their Undo. */
    val pendingDeletes: StateFlow<Set<ChatId>> = pending

    private val channel = Channel<InboxMessage>(Channel.BUFFERED)
    val messages = channel.receiveAsFlow()

    fun swipe(
        row: ChatRow,
        action: SwipeAction,
    ) {
        when (action) {
            SwipeAction.PIN -> perform(row, ChatAction.PIN)
            SwipeAction.ARCHIVE -> perform(row, ChatAction.ARCHIVE)
            SwipeAction.MUTE -> perform(row, ChatAction.MUTE)
            SwipeAction.MARK_READ -> perform(row, ChatAction.READ)
            SwipeAction.LOW_PRIORITY -> perform(row, ChatAction.LOW_PRIORITY)
            SwipeAction.DELETE -> perform(row, ChatAction.DELETE)
            SwipeAction.MOVE_FOLDER -> if (row.movesFolder) perform(row, ChatAction.MOVE_FOLDER)
            SwipeAction.OFF -> Unit
        }
    }

    fun perform(
        row: ChatRow,
        action: ChatAction,
    ) {
        val chat = row.chat
        scope.launch {
            when (action) {
                ChatAction.PIN -> {
                    pin(chat)
                }

                ChatAction.READ -> {
                    actions.setRead(chat.id, read = chat.unreadCount > 0)
                }

                ChatAction.MUTE -> {
                    actions.setMuted(chat.id, !chat.isMuted)
                }

                ChatAction.ARCHIVE -> {
                    if (chat.isArchived) {
                        actions.setArchived(chat.id, false)
                    } else {
                        undoable(
                            chat,
                            R.string.inbox_archived,
                            { actions.setArchived(chat.id, true) },
                        ) { actions.setArchived(chat.id, false) }
                    }
                }

                ChatAction.LOW_PRIORITY -> {
                    if (chat.isLowPriority) {
                        actions.setLowPriority(chat.id, false)
                    } else {
                        undoable(chat, R.string.inbox_low_priority_done, { actions.setLowPriority(chat.id, true) }) {
                            actions.setLowPriority(chat.id, false)
                        }
                    }
                }

                ChatAction.OBSCURE -> {
                    actions.setObscured(chat.id, !chat.isObscured)
                }

                ChatAction.MOVE_FOLDER -> {
                    moveFolder(chat, if (chat.folder == ChatFolder.GENERAL) ChatFolder.PRIMARY else ChatFolder.GENERAL)
                }

                // Block asks its question first and comes in through [block].
                ChatAction.BLOCK -> {
                    return@launch
                }

                ChatAction.DELETE -> {
                    delete(chat)
                }
            }
        }
    }

    /**
     * Whether Block is on this row's sheet (owner, 2026-12-11: "a way to block senders or mark
     * them as spam"): only where the network blocks from here, and not for a merged chat,
     * which is several people's chats on several networks.
     */
    fun blockChoice(row: ChatRow): BlockChoice? {
        val can = actions.capabilitiesOf(row.network)
        return when {
            row.isMerged || can?.block != true -> null
            can.reportSpam -> BlockChoice.BLOCK_OR_REPORT
            else -> BlockChoice.BLOCK
        }
    }

    /** Blocks on the network, after the question; the chat leaves, or the network's reason is said. */
    fun block(
        row: ChatRow,
        reportSpam: Boolean,
    ) {
        scope.launch {
            try {
                actions.block(row.id, reportSpam)
                channel.send(InboxMessage(R.string.inbox_blocked, row.title))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                android.util.Log.w("PingMeInbox", "Could not block ${row.id.value}", e)
                channel.send(InboxMessage(R.string.inbox_block_failed, row.title))
            }
        }
    }

    /** One tap with Undo, like archive: the chat leaves this list straight away. */
    private suspend fun moveFolder(
        chat: org.pingme.core.model.Chat,
        to: ChatFolder,
    ) {
        val back = chat.folder ?: ChatFolder.PRIMARY
        undoable(
            chat,
            if (to == ChatFolder.GENERAL) R.string.inbox_moved_general else R.string.inbox_moved_primary,
            { actions.moveFolder(chat.id, to) },
        ) { actions.moveFolder(chat.id, back) }
    }

    /**
     * One action on every selected chat. Unlike a single row's action these do not toggle:
     * "Mark read" reads them all, "Mute" mutes them all. Delete has no Undo, so the screen
     * asks first.
     */
    fun bulk(
        rows: List<ChatRow>,
        action: BulkAction,
    ) {
        if (rows.isEmpty()) return
        if (action == BulkAction.MERGE) return mergeAll(rows)
        scope.launch {
            rows.forEach { row ->
                val id = row.chat.id
                when (action) {
                    BulkAction.READ -> actions.setRead(id, read = true)
                    BulkAction.UNREAD -> actions.setRead(id, read = false)
                    BulkAction.MUTE -> actions.setMuted(id, true)
                    BulkAction.ARCHIVE -> actions.setArchived(id, true)
                    BulkAction.LOW_PRIORITY -> actions.setLowPriority(id, true)
                    BulkAction.DELETE -> actions.delete(id)
                    BulkAction.MOVE_GENERAL -> actions.moveFolder(id, ChatFolder.GENERAL)
                    BulkAction.MERGE -> Unit
                }
            }
            channel.send(InboxMessage(bulkDone(action), rows.size.toString()))
        }
    }

    // Any one-to-one chats, any networks, into one merged chat (owner, Phase 7); a refusal is said plainly.
    private fun mergeAll(rows: List<ChatRow>) {
        val merge = merges ?: return
        scope.launch {
            try {
                merge.merge(rows.map { it.chat.id })
                channel.send(InboxMessage(R.string.inbox_bulk_merged, rows.size.toString()))
            } catch (e: org.pingme.core.service.merge.MergeRefusedException) {
                channel.send(InboxMessage(R.string.inbox_bulk_merged, null, plain = e.message))
            }
        }
    }

    @StringRes
    private fun bulkDone(action: BulkAction): Int =
        when (action) {
            BulkAction.MOVE_GENERAL -> R.string.inbox_bulk_general
            BulkAction.READ -> R.string.inbox_bulk_read
            BulkAction.UNREAD -> R.string.inbox_bulk_unread
            BulkAction.MUTE -> R.string.inbox_bulk_muted
            BulkAction.ARCHIVE -> R.string.inbox_bulk_archived
            BulkAction.LOW_PRIORITY -> R.string.inbox_bulk_low_priority
            BulkAction.MERGE -> R.string.inbox_bulk_merged
            BulkAction.DELETE -> R.string.inbox_bulk_deleted
        }

    /** Tells the user something without an Undo, such as why a request failed. */
    fun tell(
        @StringRes text: Int,
        chatTitle: String? = null,
    ) {
        channel.trySend(InboxMessage(text, chatTitle))
    }

    private suspend fun pin(chat: Chat) {
        if (chat.isPinned) {
            actions.setPinned(chat.id, false)
        } else if (!actions.setPinned(chat.id, true)) {
            channel.send(InboxMessage(R.string.inbox_pin_limit, null))
        }
    }

    private suspend fun undoable(
        chat: Chat,
        @StringRes text: Int,
        doIt: suspend () -> Unit,
        undo: suspend () -> Unit,
    ) {
        val wasPinned = chat.isPinned
        doIt()
        channel.send(
            InboxMessage(text, chat.title(), undo = {
                scope.launch {
                    undo()
                    if (wasPinned) actions.setPinned(chat.id, true)
                }
            }),
        )
    }

    private suspend fun delete(chat: Chat) {
        pending.update { it + chat.id }
        channel.send(
            InboxMessage(
                R.string.inbox_deleted,
                chat.title(),
                undo = { pending.update { it - chat.id } },
                onGone = {
                    scope.launch {
                        if (chat.id in pending.value) {
                            actions.delete(chat.id)
                            pending.update { it - chat.id }
                        }
                    }
                },
            ),
        )
    }

    private fun Chat.title() = nameOverride ?: title
}
