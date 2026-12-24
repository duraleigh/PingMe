// SPDX-License-Identifier: AGPL-3.0-or-later
package org.pingme.core.service

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.pingme.core.connector.ConnectorEvent
import org.pingme.core.connector.chat
import org.pingme.core.connector.person
import org.pingme.core.model.ChatId
import org.pingme.core.model.ChatKind
import org.pingme.core.model.KeywordRule
import org.pingme.core.model.KeywordRuleId
import org.pingme.core.model.KeywordScope
import org.pingme.core.model.MessageKind
import org.pingme.core.model.NotificationMode
import org.pingme.core.model.Person
import org.pingme.core.service.notify.MessageNotifications
import org.pingme.core.service.notify.NotificationTaps
import org.robolectric.Shadows.shadowOf

/** Posting, clearing, and what counts as new (BUILD_PLAN.md P4.1; owner, Gate G2). */
class NotificationRouterTest : ServiceTest() {
    private val manager
        get() =
            ApplicationProvider
                .getApplicationContext<Context>()
                .getSystemService(NotificationManager::class.java)

    private val chatId: ChatId get() = accountId.chat("c1")

    private fun posted() =
        shadowOf(manager).allNotifications.filter {
            it.group == "org.pingme.messages" &&
                !it.isGroupSummary()
        }

    private fun android.app.Notification.isGroupSummary() = flags and android.app.Notification.FLAG_GROUP_SUMMARY != 0

    private fun textOf(notification: android.app.Notification) =
        notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()

    private suspend fun seed() {
        accounts.upsert(account())
        applier.applyChats(listOf(chatSnapshot()))
        shadowOf(ApplicationProvider.getApplicationContext<android.app.Application>())
            .grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    private suspend fun arrive(event: ConnectorEvent.NewMessage) {
        val fresh = router.isFresh(event)
        applier.apply(event)
        router.onEvent(event, fresh)
    }

    @Test
    fun aNewMessagePostsOnceAndARepeatOfItDoesNot() =
        runBlocking {
            seed()
            val event = ConnectorEvent.NewMessage(accountId, messageSnapshot("m1", body = "On my way"))
            arrive(event)
            assertEquals(1, posted().size)
            val shown = textOf(posted().single())
            // The same message again (a reaction or a status change re-sends it) stays quiet.
            manager.cancelAll()
            arrive(event)
            assertTrue("a known message does not notify again", posted().isEmpty())
            assertEquals("On my way", shown)
        }

    @Test
    fun theNotificationOpensItsChatAndOffersReplyAndMarkRead() =
        runBlocking {
            seed()
            arrive(ConnectorEvent.NewMessage(accountId, messageSnapshot("m1")))
            val notification = posted().single()
            val intent = shadowOf(notification.contentIntent).savedIntent
            assertEquals(chatId, NotificationTaps.chatIn(intent))
            assertEquals(listOf("Reply", "Mark read"), notification.actions.map { it.title.toString() })
        }

    @Test
    fun readingTheChatTakesTheNotificationDown() =
        runBlocking {
            seed()
            arrive(ConnectorEvent.NewMessage(accountId, messageSnapshot("m1")))
            assertEquals(1, posted().size)
            router.clear(chatId)
            assertTrue(posted().isEmpty())
        }

    @Test
    fun aChatReadOnThePhoneTakesItsNotificationDown() =
        runBlocking {
            seed()
            arrive(ConnectorEvent.NewMessage(accountId, messageSnapshot("m1")))
            assertEquals(1, posted().size)
            val read = chatSnapshot().copy(unreadCount = 0)
            applier.apply(ConnectorEvent.ChatUpdated(accountId, read))
            router.onEvent(ConnectorEvent.ChatUpdated(accountId, read), fresh = false)
            assertTrue(posted().isEmpty())
            assertTrue("the group line goes with it", shadowOf(manager).allNotifications.isEmpty())
        }

    @Test
    fun withPingMeOpenNothingLandsInTheShade() =
        runBlocking {
            seed()
            presence.appVisible = true
            arrive(ConnectorEvent.NewMessage(accountId, messageSnapshot("m1")))
            assertTrue(posted().isEmpty())
            presence.appVisible = false
            arrive(ConnectorEvent.NewMessage(accountId, messageSnapshot("m2")))
            assertEquals(1, posted().size)
        }

    @Test
    fun theChatOnScreenDoesNotNotify() =
        runBlocking {
            seed()
            presence.visible = chatId
            arrive(ConnectorEvent.NewMessage(accountId, messageSnapshot("m1")))
            assertTrue(posted().isEmpty())
            presence.visible = null
            arrive(ConnectorEvent.NewMessage(accountId, messageSnapshot("m2")))
            assertEquals(1, posted().size)
        }

    @Test
    fun aPictureReadsAsSentAPicture() =
        runBlocking {
            seed()
            val picture =
                messageSnapshot(
                    "m1",
                    body = "",
                ).let { it.copy(message = it.message.copy(kind = MessageKind.IMAGE)) }
            arrive(ConnectorEvent.NewMessage(accountId, picture))
            assertEquals("sent a picture", textOf(posted().single()))
        }

    private val sounds get() =
        org.pingme.core.store
            .ChatOverridesRepository(db)

    private fun jo() = Person(accountId.person("jo"), accountId, "Jo Park", null, "jo", null, null)

    private fun group(vararg people: Person) =
        chatSnapshot("g1", title = "Trio").copy(kind = ChatKind.GROUP, participants = people.toList())

    private fun inTheGroup(
        who: Person,
        remote: String,
    ) = messageSnapshot(remote, chatRemote = "g1").let {
        ConnectorEvent.NewMessage(accountId, it.copy(message = it.message.copy(senderId = who.id), sender = who))
    }

    private fun soundOf(notification: android.app.Notification) =
        manager.getNotificationChannel(notification.channelId).sound?.toString()

    // The owner, 2026-12-23: a sound follows its person into every group; nobody picks one sound for the group.
    @Test
    fun inAGroupEachPersonSoundsLikeTheirOwnChat() =
        runBlocking {
            seed()
            applier.applyChats(
                listOf(chatSnapshot("c2", title = "Jo Park").copy(participants = listOf(jo())), group(sam(), jo())),
            )
            sounds.setNotification(chatId, "content://sound/sam", null)
            sounds.setNotification(accountId.chat("c2"), "content://sound/jo", null)
            sounds.setNotification(accountId.chat("g1"), "content://sound/group", null)
            arrive(inTheGroup(sam(), "m1"))
            assertEquals("content://sound/sam", soundOf(posted().single()))
            // It is still the group's notification: it opens the group, not the sender's own chat.
            assertEquals(accountId.chat("g1").value, posted().single().shortcutId)
            manager.cancelAll()
            arrive(inTheGroup(jo(), "m2"))
            assertEquals("content://sound/jo", soundOf(posted().single()))
            assertEquals(accountId.chat("g1").value, posted().single().shortcutId)
        }

    @Test
    fun someoneWithNoSoundOfTheirOwnSoundsLikeTheGroup() =
        runBlocking {
            seed()
            applier.applyChats(
                listOf(chatSnapshot("c2", title = "Jo Park").copy(participants = listOf(jo())), group(sam(), jo())),
            )
            sounds.setNotification(chatId, "content://sound/sam", null)
            arrive(inTheGroup(jo(), "m1"))
            assertEquals(NotificationRouter.DEFAULT_CHANNEL, posted().single().channelId)
            manager.cancelAll()
            sounds.setNotification(accountId.chat("g1"), "content://sound/group", null)
            arrive(inTheGroup(jo(), "m2"))
            assertEquals("content://sound/group", soundOf(posted().single()))
        }

    @Test
    fun aMutedGroupStaysSilentWhoeverWrites() =
        runBlocking {
            seed()
            applier.applyChats(listOf(group(sam(), jo())))
            sounds.setNotification(chatId, "content://sound/sam", null)
            chats.update(accountId.chat("g1")) { it.copy(isMuted = true) }
            arrive(inTheGroup(sam(), "m1"))
            assertTrue("a muted group does not notify", posted().isEmpty())
        }

    @Test
    fun aSoundSetOnAMergedChatFollowsThePersonIntoAGroup() =
        runBlocking {
            seed()
            applier.applyChats(listOf(chatSnapshot("merged", title = "Sam Ortiz"), group(sam(), jo())))
            chats.update(chatId) { it.copy(mergedInto = accountId.chat("merged")) }
            sounds.setNotification(accountId.chat("merged"), "content://sound/merged", null)
            arrive(inTheGroup(sam(), "m1"))
            assertEquals("content://sound/merged", soundOf(posted().single()))
        }

    // A network may name one person twice (once in their own chat, once in a group): the number ties them.
    @Test
    fun aPersonNamedTwiceIsFoundByTheirNumber() =
        runBlocking {
            seed()
            val alone = Person(accountId.person("p-alone"), accountId, "Ana Ruiz", "+15550100", "ana", null, null)
            val inGroup = alone.copy(id = accountId.person("p-group"))
            applier.applyChats(
                listOf(
                    chatSnapshot("c3", title = "Ana Ruiz").copy(participants = listOf(alone)),
                    group(sam(), inGroup),
                ),
            )
            sounds.setNotification(accountId.chat("c3"), "content://sound/ana", null)
            arrive(inTheGroup(inGroup, "m1"))
            assertEquals("content://sound/ana", soundOf(posted().single()))
        }

    @Test
    fun aKeywordNamesItselfAndBeatsMute() =
        runBlocking {
            seed()
            chats.update(chatId) { it.copy(isMuted = true) }
            settings.upsertKeywordRule(
                KeywordRule(KeywordRuleId("k1"), "urgent", true, false, KeywordScope.All, "keyword_k1", true),
            )
            arrive(ConnectorEvent.NewMessage(accountId, messageSnapshot("m1", body = "This is URGENT")))
            val notification = posted().single()
            assertTrue(notification.channelId.startsWith("keyword_k1"))
            assertEquals("Keyword: urgent", notification.extras.getString(android.app.Notification.EXTRA_SUB_TEXT))
            arrive(ConnectorEvent.NewMessage(accountId, messageSnapshot("m2", body = "nothing special")))
            assertEquals("the muted chat stays quiet without the keyword", 1, posted().size)
        }

    @Test
    fun anAccountSetToOffNeverNotifies() =
        runBlocking {
            seed()
            accounts.upsert(account().copy(notificationMode = NotificationMode.OFF))
            arrive(ConnectorEvent.NewMessage(accountId, messageSnapshot("m1")))
            assertTrue(posted().isEmpty())
        }

    @Test
    fun aOneTimeCodeGetsACopyButtonAndAutoCopyPutsItOnTheClipboard() =
        runBlocking {
            seed()
            arrive(
                ConnectorEvent.NewMessage(accountId, messageSnapshot("m1", body = "Your verification code is 482913")),
            )
            assertEquals(
                listOf("Reply", "Mark read", "Copy code"),
                posted().single().actions.map { it.title.toString() },
            )
            val clipboard =
                ApplicationProvider.getApplicationContext<Context>().getSystemService(
                    android.content.ClipboardManager::class.java,
                )
            assertTrue("nothing copied until auto-copy is on", clipboard.primaryClip == null)
            settings.updateApp { it.copy(notifications = it.notifications.copy(autoCopyCodes = true)) }
            arrive(ConnectorEvent.NewMessage(accountId, messageSnapshot("m2", body = "G-555123 is your Google code")))
            assertEquals(
                "555123",
                clipboard.primaryClip
                    ?.getItemAt(0)
                    ?.text
                    ?.toString(),
            )
        }

    @Test
    fun freshMeansIncomingAndUnknown() =
        runBlocking {
            seed()
            val incoming = ConnectorEvent.NewMessage(accountId, messageSnapshot("m1"))
            assertTrue(router.isFresh(incoming))
            applier.apply(incoming)
            assertFalse(router.isFresh(incoming))
            assertFalse(router.isFresh(ConnectorEvent.NewMessage(accountId, messageSnapshot("m2", outgoing = true))))
            assertEquals(MessageNotifications.MESSAGE_ID, 100)
        }
}
