// SPDX-License-Identifier: AGPL-3.0-or-later
package org.pingme.connectors.gmessages

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import org.pingme.connectors.gmessages.bridge.GmBridge
import org.pingme.connectors.gmessages.bridge.GmCursor
import org.pingme.connectors.gmessages.bridge.GmError
import org.pingme.connectors.gmessages.bridge.GmEvent
import org.pingme.connectors.gmessages.bridge.GmMedia
import org.pingme.connectors.gmessages.bridge.GmMessage
import org.pingme.connectors.gmessages.bridge.GmSendRequest
import org.pingme.connectors.gmessages.bridge.GmSession
import org.pingme.connectors.gmessages.bridge.GoBridge
import org.pingme.connectors.gmessages.bridge.gmJson
import org.pingme.core.connector.ActionNeededException
import org.pingme.core.connector.ChatSnapshot
import org.pingme.core.connector.ConnectorEvent
import org.pingme.core.connector.CredentialStore
import org.pingme.core.connector.Diag
import org.pingme.core.connector.MessageSnapshot
import org.pingme.core.connector.OutgoingAttachment
import org.pingme.core.connector.OutgoingMessage
import org.pingme.core.connector.SendResult
import org.pingme.core.connector.UnsupportedCapabilityException
import org.pingme.core.connector.attachment
import org.pingme.core.connector.chat
import org.pingme.core.connector.message
import org.pingme.core.connector.person
import org.pingme.core.connector.remoteId
import org.pingme.core.model.AccountId
import org.pingme.core.model.Attachment
import org.pingme.core.model.AttachmentKind
import org.pingme.core.model.ChatId
import org.pingme.core.model.ConnectionState
import org.pingme.core.model.Message
import org.pingme.core.model.MessageId
import org.pingme.core.model.MessageKind
import org.pingme.core.model.MessageStatus
import org.pingme.core.model.Transport
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * One account's live pairing (BUILD_PLAN.md P3.2): the bridge session, the event loop
 * that turns the phone's events into [ConnectorEvent]s, and every request on it.
 *
 * Sending is asynchronous on Google Messages: the phone accepts the request, then echoes
 * the message back with the same tmpId. [send] waits for that echo so the pending bubble
 * becomes the real message; if the echo is slow, a provisional copy stands in and is
 * swapped for the real one when it arrives.
 */
@Suppress("TooManyFunctions") // One function per thing the connector can ask of the phone.
internal class GmessagesSession(
    val accountId: AccountId,
    bridge: GmBridge,
    authJson: String,
    private val credentialRef: String,
    private val credentials: CredentialStore,
    private val clock: Clock,
    /**
     * Sends waiting for the phone's copy, by tmpId. The connector keeps the list across
     * connections: a network change makes a new session, and the copy of a send from the one
     * before must still find it.
     */
    private val outgoing: ConcurrentHashMap<String, Outgoing> = ConcurrentHashMap(),
) {
    val go = GoBridge(accountId)

    private val ready = CompletableDeferred<Unit>()

    /**
     * Whether the phone has said it is ready on this connection, waiting up to [wait] for it:
     * a connection only just opened is not one to send on yet. On a real-time dispatcher, as
     * the phone's word comes from the bridge's own thread.
     */
    suspend fun awaitReady(wait: kotlin.time.Duration): Boolean =
        ready.isCompleted || withContext(Dispatchers.Default) { withTimeoutOrNull(wait) { ready.await() } } != null

    /** The phone's events, plus connector events the session makes itself (stand-in removals). */
    private val events = Channel<Any>(Channel.UNLIMITED)
    private val session: GmSession =
        bridge.newSession(authJson) { json ->
            try {
                events.trySend(go.parse(json))
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                Log.w(TAG, "Unreadable event from the bridge", e)
            }
        }

    private val myReactions = ConcurrentHashMap<String, String>()
    private val connected = AtomicBoolean(false)

    @Volatile private var chats: List<ChatSnapshot>? = null

    private val chatLines = ChatLineNotes()

    // One listing at a time: the session and the supervisor both ask for it on connecting.
    private val listing = Mutex()

    /** Connects, then streams events until [close] or a failure. */
    fun flow(): Flow<ConnectorEvent> =
        channelFlow {
            try {
                val opening = clock.now()
                request { session.connect() }
                Diag.connection(TAG, "Connection opened in ${clock.now() - opening}; waiting for the phone")
                for (event in events) {
                    when (event) {
                        is GmEvent -> handle(event)
                        is ConnectorEvent -> send(event)
                    }
                }
            } finally {
                // A send still waiting for its copy is left to its own short wait: the list
                // outlives this connection, and the next one's messages can answer it.
                session.disconnect()
            }
        }

    fun close() {
        events.close()
    }

    private suspend fun ProducerScope<ConnectorEvent>.handle(event: GmEvent) {
        noteForDiary(event)
        endOfSession(event)?.let { throw it }
        when (event) {
            is GmEvent.Ready -> {
                ready(event)
            }

            is GmEvent.AuthUpdated -> {
                credentials.save(credentialRef, event.auth.toByteArray())
            }

            is GmEvent.Message -> {
                echoOrForward(event)
            }

            else -> {
                dataEvents(event).forEach { send(it) }
            }
        }
    }

    /** Chats, messages, typing, and settings: what GoBridge turns into connector events. */
    private suspend fun dataEvents(event: GmEvent): List<ConnectorEvent> =
        when (event) {
            is GmEvent.Typing -> {
                typingEvents(event)
            }

            is GmEvent.Settings -> {
                if (!event.settings.rcsEnabled) Log.i(TAG, "RCS is off in Google Messages; texts go as SMS")
                go.translate(event)
            }

            else -> {
                go.translate(event)
            }
        }

    /** Typing in a chat not listed yet (it can arrive before the list) fetches that chat first. */
    private suspend fun typingEvents(event: GmEvent.Typing): List<ConnectorEvent> {
        if (go.knows(event.conversationId)) return go.translate(event)
        val chat =
            try {
                go.chat(go.conversation(request { session.getConversation(event.conversationId) }))
            } catch (e: CancellationException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                Log.w(TAG, "Typing in an unknown chat ${event.conversationId}", e)
                return emptyList()
            }
        return listOf(ConnectorEvent.ChatUpdated(accountId, chat)) + go.translate(event)
    }

    /** What the connection itself said, for the connection diary (owner, 2026-11-01). */
    private fun noteForDiary(event: GmEvent) {
        val line =
            when (event) {
                is GmEvent.Ready -> "The phone is ready (resync=${event.resync})"
                is GmEvent.Inactive -> "Another web client took over: ${event.reason}"
                is GmEvent.Phone -> if (event.responding) "The phone answers again" else "The phone stopped answering"
                is GmEvent.TemporaryError -> "Temporary error: ${event.error}"
                is GmEvent.Recovered -> "Recovered"
                is GmEvent.NoData -> "Nothing has arrived for a long while"
                is GmEvent.Fatal -> "Fatal: ${event.error}"
                is GmEvent.Reconnect -> "Stalled: never became ready"
                is GmEvent.LoggedOut -> "Logged out: ${event.reason}"
                else -> return
            }
        Diag.connection(TAG, line)
    }

    /** The events that end the session: unpaired needs the user; the rest get a reconnect. */
    private fun endOfSession(event: GmEvent): Exception? =
        when (event) {
            is GmEvent.LoggedOut -> loggedOut("Google Messages has unpaired Parley (${event.reason}). Pair again.")
            is GmEvent.Fatal -> IOException("Google Messages connection failed: ${event.error}")
            is GmEvent.Reconnect -> IOException("Google Messages connection stalled; reconnecting")
            else -> null
        }

    private suspend fun ProducerScope<ConnectorEvent>.ready(event: GmEvent.Ready) {
        val first = !connected.getAndSet(true)
        ready.complete(Unit)
        // Connected as soon as the phone says so: sending works from here, and reading
        // through every chat first kept the bar on "reconnecting" (owner, 2026-11-01).
        if (first) send(ConnectorEvent.State(accountId, ConnectionState.Connected))
        if (first || event.resync) {
            val listed = if (first) syncChats() else listChats()
            listed.forEach { send(ConnectorEvent.ChatUpdated(accountId, it)) }
            // Conversations now folded into another chat leave no row of their own behind.
            go.aliases().forEach { send(ConnectorEvent.ChatRemoved(accountId, accountId.chat(it))) }
        }
    }

    /** A message echoing one of our sends completes the waiting send instead of arriving as new. */
    private suspend fun ProducerScope<ConnectorEvent>.echoOrForward(event: GmEvent.Message) {
        val msg = event.message
        chatLines.note(msg)
        val translated = go.translate(event)
        val match = matchOutgoing(msg)
        Log.i(
            TAG,
            "message id=${msg.id} conv=${msg.conversationId} tmpId=${msg.tmpId} status=${msg.statusName} " +
                "fromMe=${msg.fromMe} old=${event.isOld} chars=${msg.text.length} media=${msg.media.size} " +
                "reactions=${msg.reactions.size} match=${match?.let {
                    if (it.waiter != null) "waiting" else "standIn"
                } ?: "none"}",
        )
        val snapshot = translated.firstOrNull { it is ConnectorEvent.NewMessage || it is ConnectorEvent.MessageUpdated }
        val waiter = match?.waiter
        val standIn = match?.standIn
        when {
            match != null && snapshot != null && waiter != null -> {
                waiter.complete(snapshotOf(snapshot))
                translated.filterIsInstance<ConnectorEvent.ReactionChanged>().forEach { send(it) }
            }

            match != null && snapshot != null && standIn != null -> {
                send(
                    ConnectorEvent.MessageRemoved(accountId, accountId.chat(go.canonical(msg.conversationId)), standIn),
                )
                send(ConnectorEvent.NewMessage(accountId, snapshotOf(snapshot)))
            }

            else -> {
                translated.forEach { send(it) }
            }
        }
    }

    /** The send a message from the phone answers, taken off the waiting list ([sendAnswered]). */
    private fun matchOutgoing(msg: GmMessage): Outgoing? {
        val key = sendAnswered(msg, outgoing, clock.now(), MATCH_WINDOW) ?: return null
        Diag.note(
            TAG,
            "Phone's message ${msg.id} answers send $key (pictures=${msg.media.size}, " +
                "went as ${msg.transport}, status ${msg.statusName})",
        )
        return outgoing.remove(key)
    }

    private fun snapshotOf(event: ConnectorEvent): MessageSnapshot =
        when (event) {
            is ConnectorEvent.NewMessage -> event.message
            is ConnectorEvent.MessageUpdated -> event.message
            else -> error("not a message event")
        }

    /** The inbox's chats, freshly listed. */
    suspend fun listChats(): List<ChatSnapshot> = listing.withLock { listNow() }

    private suspend fun listNow(): List<ChatSnapshot> {
        val found = ArrayList<ChatSnapshot>()
        var cursor: String? = ""
        var pages = 0
        while (cursor != null && pages < CHAT_PAGES) {
            val from: String = cursor
            val page = go.conversationPage(request { session.listConversations("inbox", CHAT_PAGE, from) })
            page.conversations
                .filter(go::hasId)
                .filterNot(go::isGone)
                .also(chatLines::listed)
                .mapTo(found, go::chat)
            cursor = page.cursor?.let { gmJson.encodeToString(GmCursor.serializer(), it) }
            pages++
        }
        return found.also { chats = it }
    }

    /** The chats from the last listing, or a fresh one. */
    suspend fun syncChats(): List<ChatSnapshot> = listing.withLock { chats ?: listNow() }

    /**
     * Up to [limit] messages older than [before] (the newest when null), newest first. A chat
     * that folds several conversations with one person starts with the newest page of each;
     * older pages follow the conversation the anchor message came from.
     */
    suspend fun syncMessages(
        chatId: ChatId,
        before: MessageId?,
        limit: Int,
    ): List<MessageSnapshot> {
        val anchor = before?.remoteId ?: return go.group(chatId.remoteId).flatMap { newestPage(it, limit) }
        val conversation = go.conversationOf(anchor) ?: chatId.remoteId
        val cursor = go.cursorBefore(anchor) ?: findCursor(conversation, anchor, limit) ?: return emptyList()
        val page = fetch(conversation, limit, cursor)
        page.messages.forEach { retireStandIn(it) }
        return page.messages
            .filter { it.id != anchor && go.isShown(it) }
            .filter { it.timestamp / MICROS_PER_MILLI < cursor.lastItemTimestamp }
            .map(go::message)
    }

    private suspend fun newestPage(
        conversation: String,
        limit: Int,
    ): List<MessageSnapshot> {
        val page = fetch(conversation, limit, null)
        page.messages.forEach { retireStandIn(it) }
        return page.messages.filter { go.isShown(it) }.map(go::message)
    }

    /** A sent message found in history retires its stand-in, as an echo would have. */
    private fun retireStandIn(msg: GmMessage) {
        val match = matchOutgoing(msg) ?: return
        match.waiter?.complete(go.message(msg))
        match.standIn?.let {
            events.trySend(
                ConnectorEvent.MessageRemoved(accountId, accountId.chat(go.canonical(msg.conversationId)), it),
            )
        }
    }

    /** After a restart nothing is remembered: page from the newest until [anchor] shows up. */
    private suspend fun findCursor(
        conversation: String,
        anchor: String,
        limit: Int,
    ): GmCursor? {
        var cursor: GmCursor? = null
        var found: GmCursor? = null
        var pages = 0
        while (found == null && pages < SEARCH_PAGES) {
            val page = fetch(conversation, limit, cursor)
            found =
                page.messages.firstOrNull { it.id == anchor }?.let { GmCursor(it.id, it.timestamp / MICROS_PER_MILLI) }
            cursor = page.cursor ?: break
            pages++
        }
        return found
    }

    private suspend fun fetch(
        conversation: String,
        limit: Int,
        cursor: GmCursor?,
    ) = go
        .messagePage(
            request {
                session.fetchMessages(
                    conversation,
                    limit,
                    cursor?.let { gmJson.encodeToString(GmCursor.serializer(), it) }.orEmpty(),
                )
            },
        ).also { page -> page.messages.forEach(chatLines::note) }

    suspend fun send(
        chatId: ChatId,
        draft: OutgoingMessage,
        progress: (Float) -> Unit,
    ): SendResult {
        // draft.forceSms is ignored: Google Messages gives a paired device no "send this one as
        // SMS"; the phone picks RCS or SMS itself (owner, 2026-10-01; checked again at Gate G3:
        // libgm's SendMessageRequest has forceRCS and nothing for SMS).
        val conversation = go.liveConversation(chatId.remoteId)
        val tmpId = tmpIdFor(draft.clientId)
        val earlier = alreadySent(conversation, tmpId, draft)
        return if (earlier != null) SendResult.Sent(earlier) else sendNew(chatId, conversation, tmpId, draft, progress)
    }

    /** Uploads the files, hands the message to the phone, and waits a short while for its copy. */
    private suspend fun sendNew(
        chatId: ChatId,
        conversation: String,
        tmpId: String,
        draft: OutgoingMessage,
        progress: (Float) -> Unit,
    ): SendResult {
        val media =
            draft.attachments.mapIndexed { i, file ->
                upload(file).also { progress((i + 1).toFloat() / draft.attachments.size) }
            }
        val waiter = CompletableDeferred<MessageSnapshot>()
        val record = Outgoing(conversation, draft.body.orEmpty(), media.size, clock.now(), waiter)
        outgoing.entries.removeIf { it.value.sentAt < record.sentAt - MATCH_WINDOW }
        outgoing[tmpId] = record
        val said = "send tmpId=$tmpId conv=$conversation chars=${draft.body.orEmpty().length} media=${media.size}"
        Log.i(TAG, said)
        Diag.note(TAG, said)
        val body = GmSendRequest(conversation, tmpId, draft.body.orEmpty(), draft.replyTo?.remoteId.orEmpty(), media)
        return handOver(body, draft, record) ?: SendResult.Sent(copyOrStandIn(chatId, draft, media, record, tmpId))
    }

    /** The phone's copy of a send it took, or a stand-in when the copy is slow to come. */
    private suspend fun copyOrStandIn(
        chatId: ChatId,
        draft: OutgoingMessage,
        media: List<GmMedia>,
        record: Outgoing,
        tmpId: String,
    ): MessageSnapshot {
        // Waited on a real-time dispatcher: the echo comes from the bridge's own thread, and a
        // caller on a test clock would otherwise skip the wait and get the stand-in.
        val echoed =
            try {
                withContext(Dispatchers.Default) { withTimeoutOrNull(ECHO_TIMEOUT) { record.waiter?.await() } }
            } catch (e: CancellationException) {
                record.watchFor(draft.clientId)
                throw e
            }
        record.waiter = null
        if (echoed == null) {
            Log.i(TAG, "send tmpId=$tmpId: no echo in $ECHO_TIMEOUT, showing a stand-in")
            Diag.note(TAG, "send tmpId=$tmpId: no answer from the phone in $ECHO_TIMEOUT, showing a stand-in")
        }
        return echoed?.keepingFiles(draft) ?: standIn(chatId, record.conversation, draft, media, tmpId, record)
    }

    /**
     * Hands a message to the phone: null when the phone took it, else why it did not go.
     *
     * "The phone did not answer" and a connection closed under the request both come after
     * Google has taken the request, so the phone may send it all the same a moment later.
     * The send then stays on the watch list, and the phone's copy takes the place of the
     * "Not sent" bubble instead of arriving beside it (owner, 2026-11-16).
     */
    private suspend fun handOver(
        body: GmSendRequest,
        draft: OutgoingMessage,
        record: Outgoing,
    ): SendResult.Failed? =
        try {
            val how = request { session.sendMessage(gmJson.encodeToString(GmSendRequest.serializer(), body)) }
            Diag.note(TAG, "send tmpId=${body.tmpId} taken by the phone ($how)")
            null
        } catch (e: CancellationException) {
            record.watchFor(draft.clientId)
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught") e: Exception,
        ) {
            val code = GmError.codeOf(e)
            val mayStillGo = code == GmError.PHONE_NOT_RESPONDING || code == GmError.NOT_CONNECTED
            if (mayStillGo) record.watchFor(draft.clientId) else outgoing.remove(body.tmpId, record)
            Log.w(TAG, "send tmpId=${body.tmpId} refused", e)
            Diag.note(
                TAG,
                "send tmpId=${body.tmpId} refused: ${e.message}" +
                    if (mayStillGo) "; the phone may still send it, watching for its copy" else "",
            )
            SendResult.Failed(sendFailure(e), retryable = code != GmError.REJECTED)
        }

    /**
     * "Try again" on a send the phone may have sent after all: the chat's newest messages are
     * read first, and when the phone's copy is there the message is not sent a second time.
     */
    private suspend fun alreadySent(
        conversation: String,
        tmpId: String,
        draft: OutgoingMessage,
    ): MessageSnapshot? {
        val earlier = outgoing[tmpId]?.takeIf { it.standIn == draft.clientId } ?: return null
        val newest =
            try {
                fetch(conversation, CHAT_PAGE, null).messages
            } catch (e: CancellationException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                Diag.note(TAG, "send tmpId=$tmpId: could not look for an earlier copy: ${e.message}")
                return null
            }
        val copy = newest.firstOrNull { sendAnswered(it, outgoing, clock.now(), MATCH_WINDOW) == tmpId } ?: return null
        outgoing.remove(tmpId, earlier)
        Diag.note(TAG, "send tmpId=$tmpId: the phone had already sent it (message ${copy.id}); not sent again")
        return go.message(copy)
    }

    /**
     * The phone's copy of a sent message names its media but not the files; PingMe has just
     * uploaded those very files, so the bubble keeps showing them instead of downloading its
     * own picture back.
     */
    private fun MessageSnapshot.keepingFiles(draft: OutgoingMessage): MessageSnapshot {
        if (draft.attachments.isEmpty() || message.attachments.isEmpty()) return this
        val attachments =
            message.attachments.mapIndexed { i, a ->
                val sent = draft.attachments.getOrNull(i) ?: return@mapIndexed a
                a.copy(localPath = sent.localPath, durationMs = a.durationMs ?: sent.durationMs)
            }
        return copy(message = message.copy(attachments = attachments))
    }

    /**
     * The phone keeps a send's tmpId only when it looks like one of its own (a UUID, as
     * Google Messages generates). PingMe's pending ids are "pending-<uuid>", so the UUID
     * inside is used, or a fresh one.
     */
    private fun tmpIdFor(clientId: MessageId): String {
        val raw = clientId.remoteId.removePrefix("pending-")
        return runCatching { UUID.fromString(raw).toString() }.getOrElse { UUID.randomUUID().toString() }
    }

    private suspend fun upload(file: OutgoingAttachment): GmMedia {
        val json =
            request { session.uploadMedia(file.localPath, file.fileName ?: File(file.localPath).name, file.mimeType) }
        return gmJson.decodeFromString(GmMedia.serializer(), json)
    }

    /** The message as sent, shown until the phone echoes the real one. */
    @Suppress("LongParameterList") // Everything the stand-in has to look like the real message.
    private fun standIn(
        chatId: ChatId,
        conversation: String,
        draft: OutgoingMessage,
        media: List<GmMedia>,
        tmpId: String,
        record: Outgoing,
    ): MessageSnapshot {
        val id = accountId.message("$STAND_IN$tmpId")
        record.standIn = id
        val now = clock.now()
        val attachments =
            draft.attachments.mapIndexed { i, file ->
                val ref = GoBridge.MediaRef(tmpId, "$i", media[i].mediaId, media[i].key, "", "")
                Attachment(
                    id = accountId.attachment("$tmpId/$i"),
                    kind = file.kind,
                    mimeType = file.mimeType,
                    fileName = file.fileName,
                    sizeBytes = File(file.localPath).length(),
                    localPath = file.localPath,
                    remoteRef = ref.encode(),
                    durationMs = file.durationMs,
                    width = null,
                    height = null,
                    isEphemeral = false,
                    savedAt = null,
                )
            }
        val message =
            Message(
                id = id,
                chatId = chatId,
                senderId = accountId.person(go.outgoingId(conversation) ?: "me"),
                sentAt = now,
                receivedAt = now,
                body = draft.body?.ifBlank { null },
                kind = attachments.firstOrNull()?.let { kindOf(it.kind) } ?: MessageKind.TEXT,
                attachments = attachments,
                replyTo = draft.replyTo,
                quote = draft.quote,
                editedAt = null,
                deletedForEveryone = false,
                status = MessageStatus.Sent,
                reactions = emptyList(),
                transport = if (go.isRcs(conversation) == false) Transport.SMS else Transport.RCS,
                // Marked as a stand-in here too, so the store can retire it when the real copy comes.
                networkRemoteId = "$STAND_IN$tmpId",
                linkPreview = null,
                isOutgoing = true,
            )
        return MessageSnapshot(message, null)
    }

    suspend fun react(
        messageId: MessageId,
        emoji: String?,
        remove: Boolean,
    ) {
        val remote = messageId.remoteId
        if (!isPhoneId(remote)) throw UnsupportedCapabilityException("Wait for the message to finish sending")
        val conversation = go.conversationOf(remote).orEmpty()
        val mine = myReactions[remote] ?: go.myReaction(remote)
        if (remove) {
            val target = emoji ?: mine ?: return
            request { session.sendReaction(conversation, remote, target, "remove") }
            myReactions.remove(remote)
        } else {
            val chosen = requireNotNull(emoji) { "an emoji to add" }
            request { session.sendReaction(conversation, remote, chosen, if (mine != null) "switch" else "add") }
            myReactions[remote] = chosen
        }
    }

    suspend fun delete(messageId: MessageId) {
        val remote = messageId.remoteId
        if (!isPhoneId(remote)) return
        request { session.deleteMessage(remote) }
    }

    /**
     * Blocks the chat's sender on the phone, optionally reporting the chat as spam too. The
     * phone then files the conversation under Spam & blocked, which PingMe already reads as gone.
     */
    suspend fun block(
        chatId: ChatId,
        reportSpam: Boolean,
    ) {
        val conversation = go.liveConversation(chatId.remoteId)
        request { session.block(conversation, reportSpam) }
        Diag.note(TAG, "Blocked a conversation on the phone (report spam=$reportSpam)")
    }

    suspend fun markRead(
        chatId: ChatId,
        upTo: MessageId,
    ) {
        // Only ids the phone gave out; its own pending and stand-in ids mean nothing to it.
        if (!isPhoneId(upTo.remoteId)) return
        val conversation = go.conversationOf(upTo.remoteId) ?: go.liveConversation(chatId.remoteId)
        request { session.markRead(conversation, upTo.remoteId) }
    }

    suspend fun typing(chatId: ChatId) = request { session.setTyping(go.liveConversation(chatId.remoteId)) }

    /** Finds or starts a chat; the new chat is announced through the event stream too. */
    suspend fun openChat(
        numbers: List<String>,
        groupName: String,
    ): ChatId {
        val json =
            try {
                request {
                    session.getOrCreateConversation(
                        gmJson.encodeToString(ListSerializer(String.serializer()), numbers),
                        groupName,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                throw inWords(e, numbers.size)
            }
        val conversation = go.conversation(json)
        // Registered now, so the id is the folded chat's; the event tells the store about it.
        val chat = go.chat(conversation)
        events.trySend(GmEvent.Conversation(conversation))
        return chat.id
    }

    /** The whole answer goes to the diary; the owner gets it in words (owner, 2026-11-01). */
    private fun inWords(
        e: Exception,
        people: Int,
    ): Exception {
        Diag.note(TAG, "No conversation for $people number(s): ${e.message}")
        return if (GmError.codeOf(e) == GmError.REJECTED) {
            IOException(if (people > 1) GROUP_REFUSED else CHAT_REFUSED, e)
        } else {
            e
        }
    }

    /** Downloads an attachment's file (full size, or the thumbnail while the phone uploads the rest). */
    suspend fun download(
        ref: GoBridge.MediaRef,
        target: File,
    ): File {
        if (target.exists()) return target
        target.parentFile?.mkdirs()
        if (ref.mediaId.isNotEmpty()) {
            request { session.downloadMedia(ref.mediaId, ref.key, target.absolutePath) }
        } else {
            request { session.downloadMedia(ref.thumbnailMediaId, ref.thumbnailKey, target.absolutePath) }
            request { session.requestFullSizeMedia(ref.messageId, ref.partId) }
        }
        return target
    }

    /** Runs a bridge call off the main thread; a logged-out answer also ends the session. */
    private suspend fun <T> request(block: () -> T): T =
        withContext(Dispatchers.IO) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Exception,
            ) {
                if (GmError.codeOf(e) == GmError.LOGGED_OUT) {
                    events.trySend(GmEvent.LoggedOut("rejected", e.message.orEmpty()))
                    throw loggedOut("Google Messages no longer accepts this pairing. Pair again.")
                }
                throw e
            }
        }

    private fun loggedOut(reason: String) = ActionNeededException(reason, GOOGLE_MESSAGES_PACKAGE)

    /** Google Messages ids are plain numbers; anything else is one of PingMe's own placeholders. */
    private fun isPhoneId(remote: String) = remote.isNotEmpty() && remote.all { it.isDigit() }

    private companion object {
        const val TAG = "PingMeGmessages"
        const val GROUP_REFUSED = "Google Messages wouldn't make this group"
        const val CHAT_REFUSED = "Google Messages wouldn't start this chat"
        const val CHAT_PAGE = 50
        const val CHAT_PAGES = 4
        const val SEARCH_PAGES = 20
        const val MICROS_PER_MILLI = 1000
        const val STAND_IN = "tmp/"
        val ECHO_TIMEOUT = 20.seconds

        /**
         * How long a send without a tmpId echo can still be matched by its text: a slow SMS
         * echo after a dropped connection otherwise left a second copy (owner, Gate G3).
         */
        val MATCH_WINDOW = 24.hours
    }
}

private const val SESSION_TAG = "PingMeGmessages"

private fun kindOf(kind: AttachmentKind) =
    when (kind) {
        AttachmentKind.IMAGE -> MessageKind.IMAGE
        AttachmentKind.VIDEO -> MessageKind.VIDEO
        AttachmentKind.VOICE -> MessageKind.VOICE
        AttachmentKind.GIF -> MessageKind.GIF
        AttachmentKind.STICKER -> MessageKind.STICKER
        AttachmentKind.CONTACT -> MessageKind.CONTACT
        AttachmentKind.LOCATION -> MessageKind.LOCATION
        AttachmentKind.AUDIO -> MessageKind.VOICE
        AttachmentKind.FILE -> MessageKind.FILE
    }

private fun sendFailure(e: Exception) =
    when (GmError.codeOf(e)) {
        GmError.PHONE_NOT_RESPONDING -> "The phone did not answer. Check Google Messages is open and online."
        GmError.NOT_CONNECTED -> "Not connected to Google Messages"
        GmError.REJECTED -> "Google Messages refused to send it"
        else -> sendTrouble(e.message.orEmpty())
    }

/** In plain words (owner, 2026-11-01: "Could not send: http2: timeout awaiting response headers"). */
private fun sendTrouble(detail: String): String {
    Log.w(SESSION_TAG, "send failed: $detail")
    return if ("timeout" in detail || "deadline" in detail) {
        "Google didn't answer in time"
    } else {
        "Could not send: ${detail.substringAfter(": ")}"
    }
}
