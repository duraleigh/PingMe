// SPDX-License-Identifier: AGPL-3.0-or-later
package org.pingme.connectors.instagram

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.pingme.connectors.instagram.bridge.IgThread
import org.pingme.connectors.instagram.bridge.IgUser
import org.pingme.core.connector.ConnectorEvent
import org.pingme.core.connector.Credentials
import org.pingme.core.connector.UnsupportedCapabilityException
import org.pingme.core.connector.chat
import org.pingme.core.model.Account
import org.pingme.core.model.AccountId
import org.pingme.core.model.ConnectionState
import org.pingme.core.model.NetworkId
import org.pingme.core.model.NotificationMode
import java.nio.file.Files

/** Block is done on Instagram itself, against the other person's Instagram id (owner, 2026-12-11). */
class IgBlockTest {
    private val bridge = FakeIgBridge()
    private val connector =
        InstagramConnector(bridge, MemoryCredentialStore(), Files.createTempDirectory("ig").toFile())
    private val account =
        Account(
            AccountId("ig"),
            NetworkId.INSTAGRAM,
            "Instagram",
            0,
            ConnectionState.Connected,
            true,
            NotificationMode.NORMAL,
            "instagram/100",
        )

    private fun connected(test: suspend () -> Unit) =
        runBlocking {
            val events = Channel<ConnectorEvent>(Channel.UNLIMITED)
            val secret = """{"sessionid":"s","csrftoken":"c","ds_user_id":"100"}""".toByteArray()
            val flow = connector.connect(account, Credentials("instagram/100", secret))
            val job = launch(Dispatchers.Default) { flow.collect { events.send(it) } }
            withTimeout(5000) { while (events.receive() !is ConnectorEvent.State) Unit }
            try {
                test()
            } finally {
                job.cancel()
            }
        }

    @Test
    fun blockingAChatBlocksTheOtherPersonOnInstagram() =
        connected {
            assertTrue(connector.capabilities.block)
            connector.block(account.id.chat(FakeInstagram.THREAD))
            // Sam's Instagram id, not the messaging id the chat is filed under.
            assertEquals(setOf("9"), bridge.network.blocked.toSet())
        }

    @Test
    fun aGroupCannotBeBlocked() =
        connected {
            val me = IgUser(FakeInstagram.ME, "8", "me", "Me", isMe = true)
            val others = listOf(IgUser("400", "6", "one", "One"), IgUser("401", "5", "two", "Two"))
            bridge.network.alsoListed += IgThread("555", longId = "555L", isGroup = true, users = others + me)
            val refused = runCatching { connector.block(account.id.chat("555")) }
            assertTrue(refused.exceptionOrNull() is UnsupportedCapabilityException)
            assertTrue(bridge.network.blocked.isEmpty())
        }
}
