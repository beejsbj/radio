package dev.burooj.cockpitradio.attachments

import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** T-223: what Android's share menu hands Radio (`ACTION_SEND`, `ACTION_SEND_MULTIPLE`) becomes a draft for a bot. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShareIntentsTest {
    private fun share(
        action: String = Intent.ACTION_SEND, type: String? = "text/plain", text: String? = null,
        subject: String? = null, streams: List<String> = emptyList(),
    ) = ShareInput(action, type, text, subject, streams)

    @Test fun `a link shared from Chrome becomes the message text, with the page title above it`() {
        val shared = ShareIntents.parse(share(text = "https://example.com/post/42", subject = "A post worth reading"))
        assertEquals(SharedContent("A post worth reading\nhttps://example.com/post/42", emptyList()), shared)
    }

    @Test fun `a title the text already holds is not repeated`() {
        val shared = ShareIntents.parse(share(text = "A post worth reading https://example.com/p", subject = "A post worth reading"))
        assertEquals("A post worth reading https://example.com/p", shared!!.text)
    }

    @Test fun `plain text with no title is the text as it came, trimmed`() {
        assertEquals(SharedContent("remember the milk", emptyList()), ShareIntents.parse(share(text = "  remember the milk\n")))
    }

    @Test fun `one shared image becomes one attachment to stage`() {
        val shared = ShareIntents.parse(share(type = "image/jpeg", streams = listOf("content://media/external/images/1")))
        assertEquals(SharedContent("", listOf("content://media/external/images/1")), shared)
    }

    @Test fun `several shared items keep their order, and a caption comes along`() {
        val shared = ShareIntents.parse(
            share(Intent.ACTION_SEND_MULTIPLE, "image/*", text = "from the trip", streams = listOf("content://a/1", "content://a/2", "content://a/3")),
        )
        assertEquals(SharedContent("from the trip", listOf("content://a/1", "content://a/2", "content://a/3")), shared)
    }

    @Test fun `something that is not a share, or shares nothing, is not a draft`() {
        assertNull(ShareIntents.parse(share(action = Intent.ACTION_VIEW, text = "x")))
        assertNull(ShareIntents.parse(ShareInput(null, null, null, null, emptyList())))
        assertNull(ShareIntents.parse(share(text = "   ")))
        assertNull(ShareIntents.parse(share(text = null, subject = "only a title")))
    }

    @Test fun `a file address or one of radio's own providers is not shared, whoever sent it`() {
        val shared = ShareIntents.parse(
            share(
                Intent.ACTION_SEND_MULTIPLE, "image/*",
                streams = listOf(
                    "file:///data/data/dev.burooj.cockpitradio/shared_prefs/keys.xml",
                    "FILE:///sdcard/x.png",
                    "content://dev.burooj.cockpitradio.files/camera/shot.jpg",
                    "content://dev.burooj.cockpitradio/anything",
                    "content://com.android.providers.media.documents/document/image%3A1",
                ),
            ),
            ownPackage = "dev.burooj.cockpitradio",
        )
        assertEquals(listOf("content://com.android.providers.media.documents/document/image%3A1"), shared!!.uris)
    }

    @Test fun `a share of only refused addresses is not a draft, and one with words keeps the words`() {
        val own = "content://dev.burooj.cockpitradio.files/camera/shot.jpg"
        assertNull(ShareIntents.parse(share(type = "image/jpeg", streams = listOf(own, "file:///x")), "dev.burooj.cockpitradio"))
        val withWords = ShareIntents.parse(share(type = "image/jpeg", text = "look", streams = listOf(own)), "dev.burooj.cockpitradio")
        assertEquals(SharedContent("look", emptyList()), withWords)
    }

    @Test fun `an address that only starts like radio's id is another app's and is kept`() {
        val other = "content://dev.burooj.cockpitradiofake.files/a"
        assertEquals(listOf(other), ShareIntents.parse(share(type = "image/*", streams = listOf(other)), "dev.burooj.cockpitradio")!!.uris)
    }

    @Test fun `reads a real ACTION_SEND intent from a browser`() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "https://example.com/rose")
            putExtra(Intent.EXTRA_SUBJECT, "Rose's recipe")
        }
        assertEquals(SharedContent("Rose's recipe\nhttps://example.com/rose", emptyList()), ShareIntents.fromIntent(intent))
    }

    @Test fun `reads a real ACTION_SEND_MULTIPLE intent with its stream list`() {
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(Uri.parse("content://p/1"), Uri.parse("content://p/2")))
        }
        assertEquals(SharedContent("", listOf("content://p/1", "content://p/2")), ShareIntents.fromIntent(intent))
    }

    @Test fun `reads a real ACTION_SEND intent with one stream`() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, Uri.parse("content://docs/9"))
        }
        assertEquals(SharedContent("", listOf("content://docs/9")), ShareIntents.fromIntent(intent))
    }

    @Test fun `the app's own launch and a notification tap are not shares`() {
        assertNull(ShareIntents.fromIntent(Intent(Intent.ACTION_MAIN)))
        assertNull(ShareIntents.fromIntent(Intent()))
    }
}
