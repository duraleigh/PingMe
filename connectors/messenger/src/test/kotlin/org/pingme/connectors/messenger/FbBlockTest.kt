// SPDX-License-Identifier: AGPL-3.0-or-later
package org.pingme.connectors.messenger

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.pingme.connectors.messenger.bridge.FbThread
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

/** Block is done on Messenger itself, against the other person in a one-to-one chat (owner, 2026-12-11). */
class FbBlockTest {
    private val bridge = FakeFbBridge()
    private val connector =
        MessengerConnector(bridge, MemoryCredentialStore(), Files.createTempDirectory("messenger").toFile())
    private val account =
        Account(
            AccountId("fb"),
            NetworkId.MESSENGER,
            "Messenger",
            0,
            ConnectionState.Connected,
            true,
            NotificationMode.NORMAL,
            "messenger/100",
        )

    private fun connected(test: suspend () -> Unit) =
        runBlocking {
            val events = Channel<ConnectorEvent>(Channel.UNLIMITED)
            val secret = """{"xs":"x","c_user":"100","datr":"d"}""".toByteArray()
            val flow = connector.connect(account, Credentials("messenger/100", secret))
            val job = launch(Dispatchers.Default) { flow.collect { events.send(it) } }
            withTimeout(5000) { while (events.receive() !is ConnectorEvent.State) Unit }
            try {
                test()
            } finally {
                job.cancel()
            }
        }

    @Test
    fun blockingAChatBlocksTheOtherPersonOnMessenger() =
        connected {
            assertTrue(connector.capabilities.block)
            connector.block(account.id.chat(FakeMessenger.THREAD))
            assertEquals(setOf(FakeMessenger.SAM), bridge.network.blocked.toSet())
        }

    @Test
    fun aGroupCannotBeBlocked() =
        connected {
            bridge.network.sessions.forEach { it.list(FbThread("900", title = "Book club", isGroup = true)) }
            val refused = runCatching { connector.block(account.id.chat("900")) }
            assertTrue(refused.exceptionOrNull() is UnsupportedCapabilityException)
            assertTrue(bridge.network.blocked.isEmpty())
        }
}
