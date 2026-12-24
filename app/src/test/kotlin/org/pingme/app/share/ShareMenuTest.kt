// SPDX-License-Identifier: AGPL-3.0-or-later
package org.pingme.app.share

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.text.SpannableString
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * PingMe is in Android's share menu for everything that can be shared (UI_DESIGN.md 5.8;
 * owner, 2026-12-11: "parley doesn't show up in the share menu" for a contact card, then
 * "add support for every thing that its possible to share"), and reads a share however the
 * other app hands it over.
 */
@RunWith(RobolectricTestRunner::class)
class ShareMenuTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val pingMe = listOf("org.pingme.app.MainActivity")
    private val card = Uri.parse("content://contacts/as_vcard/1")
    private val photo = Uri.parse("content://media/photo/2")

    private fun offered(
        action: String,
        type: String?,
    ) = context.packageManager
        .queryIntentActivities(Intent(action).setType(type).setPackage(context.packageName), 0)
        .map { it.activityInfo.name }

    /**
     * A share must not open a second PingMe window: one left behind sent a voice note to the
     * wrong person (owner, 2026-12-14). The manifest overrules the new window a share asks for.
     */
    @Test
    fun aShareArrivesAtTheOneWindow() {
        val share = Intent(Intent.ACTION_SEND).setType("text/plain").setPackage(context.packageName)
        val shared =
            context.packageManager
                .queryIntentActivities(share, 0)
                .single()
                .activityInfo
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TASK, shared.launchMode)
        assertEquals(ActivityInfo.DOCUMENT_LAUNCH_NEVER, shared.documentLaunchMode)
        // Every other way in (the launcher icons, the side key's shortcut) is the same activity.
        val all =
            context.packageManager
                .getPackageInfo(context.packageName, PackageManager.GET_ACTIVITIES)
                .activities
                .orEmpty()
        val pingMeOwn = all.filter { it.name.startsWith("org.pingme.app.") }
        assertTrue(pingMeOwn.isNotEmpty())
        for (door in pingMeOwn) {
            assertEquals(door.name, "org.pingme.app.MainActivity", door.targetActivity ?: door.name)
        }
    }

    @Test
    fun everyKindOfThingIsOfferedPingMe() {
        val kinds =
            listOf(
                "text/plain",
                "text/x-vcard",
                "text/vcard",
                "text/calendar",
                "text/html",
                "text/csv",
                "image/png",
                "video/mp4",
                "audio/ogg",
                "application/pdf",
                "font/ttf",
                "model/gltf+json",
                "message/rfc822",
                "multipart/related",
                "chemical/x-pdb",
                "*/*",
            )
        for (type in kinds) {
            assertEquals(type, pingMe, offered(Intent.ACTION_SEND, type))
            assertEquals(type, pingMe, offered(Intent.ACTION_SEND_MULTIPLE, type))
        }
    }

    @Test
    fun aShareThatNamesNoKindIsOfferedPingMeToo() {
        assertEquals(pingMe, offered(Intent.ACTION_SEND, null))
        assertEquals(pingMe, offered(Intent.ACTION_SEND_MULTIPLE, null))
    }

    @Test
    fun onlySharesAreOffered() {
        assertTrue(offered(Intent.ACTION_EDIT, "text/plain").isEmpty())
        assertNull(ShareRequests.payloadOf(Intent(Intent.ACTION_VIEW).putExtra(Intent.EXTRA_TEXT, "hello")))
        assertNull(ShareRequests.payloadOf(Intent(Intent.ACTION_SEND).setType("text/plain")))
    }

    @Test
    fun plainAndStyledWordsAreBothRead() {
        val plain = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "see you at 7")
        assertEquals("see you at 7", ShareRequests.payloadOf(plain)?.text)
        val styled = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, SpannableString("see you at 7"))
        assertEquals("see you at 7", ShareRequests.payloadOf(styled)?.text)
    }

    @Test
    fun severalTextsSharedAtOnceAreReadOneToALine() {
        val several =
            Intent(Intent.ACTION_SEND_MULTIPLE)
                .putCharSequenceArrayListExtra(Intent.EXTRA_TEXT, arrayListOf<CharSequence>("one", "two"))
        assertEquals("one\ntwo", ShareRequests.payloadOf(several)?.text)
    }

    @Test
    fun aFileIsReadAsOneOrAsAListUnderEitherAction() {
        val one = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, card)
        assertEquals(listOf(card), ShareRequests.payloadOf(one)?.uris)
        val list =
            Intent(
                Intent.ACTION_SEND_MULTIPLE,
            ).putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(card, photo))
        assertEquals(listOf(card, photo), ShareRequests.payloadOf(list)?.uris)
        val oneAsMany = Intent(Intent.ACTION_SEND_MULTIPLE).putExtra(Intent.EXTRA_STREAM, card)
        assertEquals(listOf(card), ShareRequests.payloadOf(oneAsMany)?.uris)
        val manyAsOne =
            Intent(
                Intent.ACTION_SEND,
            ).putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(card, photo))
        assertEquals(listOf(card, photo), ShareRequests.payloadOf(manyAsOne)?.uris)
    }

    @Test
    fun whatIsOnlyOnTheClipIsRead() {
        val clip = ClipData.newRawUri("card", card).apply { addItem(ClipData.Item("call them")) }
        val share = Intent(Intent.ACTION_SEND).setType("text/x-vcard").apply { clipData = clip }
        val payload = ShareRequests.payloadOf(share)
        assertEquals(listOf(card), payload?.uris)
        assertEquals("call them", payload?.text)
    }

    @Test
    fun aFileNamedTwiceIsSentOnce() {
        val share =
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, card).apply {
                clipData =
                    ClipData.newRawUri("card", card)
            }
        assertEquals(listOf(card), ShareRequests.payloadOf(share)?.uris)
    }

    @Test
    fun aSubjectLineIsTheWordsOnlyWhenThereAreNoOthers() {
        val both =
            Intent(
                Intent.ACTION_SEND,
            ).putExtra(Intent.EXTRA_SUBJECT, "A page").putExtra(Intent.EXTRA_TEXT, "https://example.org")
        assertEquals("https://example.org", ShareRequests.payloadOf(both)?.text)
        val subjectOnly = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_SUBJECT, "A page")
        assertEquals("A page", ShareRequests.payloadOf(subjectOnly)?.text)
    }
}
