package dev.burooj.cockpitradio.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * T-216: enrolment keeps Burooj's voice print and nothing else. The reading never touches storage;
 * the store holds one small file of numbers, and a print from another model is never used.
 */
class EnrolmentTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun reading(seconds: Double) = TaggedPrinter.silence(1.0) + TaggedPrinter.buroojs(seconds) + TaggedPrinter.silence(1.0)

    @Test fun `enrolment stores the voice print only, never audio`() {
        val files = tmp.newFolder("files")
        val store = OwnVoiceStore(java.io.File(files, OwnVoiceStore.DIR))
        val reading = reading(12.0)

        val outcome = Enrolment.enrol(reading, TaggedPrinter(), now = 1_000) as Enrolment.Outcome.Enrolled
        store.save(outcome.profile)

        val kept = files.walkTopDown().filter { it.isFile }.toList()
        assertEquals("one file, the print", listOf("voice-print.json"), kept.map { it.name })
        val text = kept.single().readText()
        assertTrue("a few hundred bytes, not ${reading.size * 4} bytes of audio: ${text.length}", text.length < 1_000)
        assertEquals(listOf(1f, 0f), store.usable()!!.vector)
        assertEquals(12f, store.usable()!!.speechSeconds, 0.1f)
        assertEquals(SpeakerPrint.MODEL, store.usable()!!.model)
        assertTrue("no audio file anywhere", files.walkTopDown().none { it.extension in setOf("wav", "pcm", "raw", "bin") })
    }

    @Test fun `the silence around the reading is left out`() {
        val speech = Enrolment.speechOnly(reading(8.0))
        assertEquals(8.0, speech.size / 16_000.0, 0.05)
    }

    @Test fun `a reading under six seconds of speech is refused`() {
        val outcome = Enrolment.enrol(reading(4.0), TaggedPrinter(), now = 0)
        assertTrue(outcome is Enrolment.Outcome.Refused)
    }

    @Test fun `a reading with someone else in it is refused, not kept`() {
        val mixed = TaggedPrinter.buroojs(9.0) + TaggedPrinter.someoneElses(6.0)
        assertTrue(Enrolment.enrol(mixed, TaggedPrinter(), now = 0) is Enrolment.Outcome.Refused)
    }

    @Test fun `a print from another model is stale, so calls don't use it`() {
        val dir = java.io.File(tmp.root, OwnVoiceStore.DIR)
        OwnVoiceStore(dir).save(TaggedPrinter.profile.copy(model = "older-model@1"))

        val store = OwnVoiceStore(dir)
        assertTrue(store.state() is OwnVoiceStore.State.Stale)
        assertNull(store.usable())
    }

    // PR #45 round 2 (Hydrogen 6, Sonnet F4): a print that won't read is shown as damaged, not as
    // never enrolled, so he knows the check is off.
    @Test fun `a print that won't read is damaged, not missing, and calls don't use it`() {
        val dir = java.io.File(tmp.root, OwnVoiceStore.DIR)
        OwnVoiceStore(dir).save(TaggedPrinter.profile)
        java.io.File(dir, "voice-print.json").writeText("{\"model\": \"ReDimNet")

        val store = OwnVoiceStore(dir)
        assertEquals(OwnVoiceStore.State.Damaged, store.state())
        assertNull(store.usable())
    }

    @Test fun `removing the voice leaves nothing behind`() {
        val dir = java.io.File(tmp.root, OwnVoiceStore.DIR)
        val store = OwnVoiceStore(dir)
        store.save(TaggedPrinter.profile)
        store.delete()
        assertEquals(OwnVoiceStore.State.None, store.state())
        assertTrue(!dir.exists())
    }
}
