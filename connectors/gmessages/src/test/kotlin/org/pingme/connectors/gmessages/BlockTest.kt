// SPDX-License-Identifier: AGPL-3.0-or-later
package org.pingme.connectors.gmessages

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.pingme.core.connector.ConnectorEvent
import org.pingme.core.connector.Credentials
import org.pingme.core.connector.chat
import org.pingme.core.model.Account
import org.pingme.core.model.AccountId
import org.pingme.core.model.ConnectionState
import org.pingme.core.model.NetworkId
import org.pingme.core.model.NotificationMode
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * Block, and Block with a spam report, are done on the phone itself, as in Google Messages
 * (owner, 2026-12-11: "a way to block senders or mark them as spam so their messages no
 * longer come to my phone").
 */
class BlockTest {
    private val bridge = FakeGmBridge()
    private val connector =
        GmessagesConnector(
            bridge,
            AllGood,
            MemoryCredentialStore(),
            Files.createTempDirectory("gmessages").toFile(),
            Clock.System,
        )
    private val account =
        Account(
            id = AccountId("gm-block"),
            network = NetworkId.GMESSAGES,
            displayName = "Phone",
            colorArgb = 0,
            state = ConnectionState.Connected,
            showInInbox = true,
            notificationMode = NotificationMode.NORMAL,
            credentialRef = "ref",
        )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val events = CopyOnWriteArrayList<ConnectorEvent>()

    @After
    fun tearDown() = scope.cancel()

    private fun connect() =
        runBlocking {
            val flow = connector.connect(account, Credentials("ref", FakeGmBridge.AUTH.encodeToByteArray()))
            scope.launch { flow.collect { events += it } }
            withTimeout(10.seconds) {
                while (events.none { it is ConnectorEvent.State && it.state == ConnectionState.Connected }) delay(20)
            }
        }

    @Test
    fun googleMessagesSaysItCanBlockAndReportSpam() {
        assertTrue(connector.capabilities.block)
        assertTrue(connector.capabilities.reportSpam)
    }

    @Test
    fun blockIsDoneOnThePhoneWithoutAReport() {
        connect()
        runBlocking { connector.block(account.id.chat("12")) }
        assertEquals(mapOf("12" to false), bridge.phone.blocked.toMap())
    }

    @Test
    fun blockAndReportSpamTellsThePhoneToReportToo() {
        connect()
        runBlocking { connector.blockAndReportSpam(account.id.chat("12")) }
        assertEquals(mapOf("12" to true), bridge.phone.blocked.toMap())
    }
}
