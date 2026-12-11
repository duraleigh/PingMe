// SPDX-License-Identifier: AGPL-3.0-or-later
package org.pingme.app.share

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * What Android offers PingMe for in its share menu (UI_DESIGN.md 5.8). A contact card is
 * shared as text/x-vcard, which is neither plain text nor a file, so it has to be named
 * (owner, 2026-12-11: "parley doesn't show up in the share menu").
 */
@RunWith(RobolectricTestRunner::class)
class ShareMenuTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun offered(
        action: String,
        type: String,
    ) = context.packageManager
        .queryIntentActivities(Intent(action).setType(type).setPackage(context.packageName), 0)
        .map { it.activityInfo.name }

    @Test
    fun aContactCardSharedFromAnotherAppIsOfferedPingMe() {
        for (type in listOf("text/x-vcard", "text/vcard")) {
            assertEquals(type, listOf("org.pingme.app.MainActivity"), offered(Intent.ACTION_SEND, type))
            assertEquals(type, listOf("org.pingme.app.MainActivity"), offered(Intent.ACTION_SEND_MULTIPLE, type))
        }
    }

    @Test
    fun whatWasSharedBeforeStillIs() {
        for (type in listOf("text/plain", "image/png", "video/mp4", "audio/ogg", "application/pdf")) {
            assertEquals(type, listOf("org.pingme.app.MainActivity"), offered(Intent.ACTION_SEND, type))
        }
    }

    @Test
    fun aKindPingMeDoesNotNameIsNotOffered() {
        assertTrue(offered(Intent.ACTION_SEND, "text/calendar").isEmpty())
    }
}
