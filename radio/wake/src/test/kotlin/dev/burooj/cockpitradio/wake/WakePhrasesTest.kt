package dev.burooj.cockpitradio.wake

import android.media.AudioDeviceInfo
import dev.burooj.cockpitradio.wake.WakePolicy.Act
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class WakePhrasesTest {
    private val spelling = WakeSpelling.parse(File("src/main/assets/wake/pieces.txt").readText())

    @Test
    fun `spells as SentencePiece itself does`() {
        // From sentencepiece 0.2 with the model's own bpe.model.
        assertArrayEquals(intArrayOf(49, 17, 215, 293, 22), spelling.tokens("Hey Radio"))
        assertArrayEquals(intArrayOf(49, 17, 132, 4, 4, 22), spelling.tokens("hey, Otto!"))
        assertArrayEquals(intArrayOf(31, 302, 195), spelling.tokens("send now"))
        assertArrayEquals(intArrayOf(183, 33, 11, 64), spelling.tokens("Hold on"))
    }

    @Test
    fun `a name keeps its letters whatever its accents`() {
        assertEquals("HEY ZOE", WakeSpelling.clean("  hey   Zoë? "))
        assertNull(spelling.tokens("42"))
    }

    @Test
    fun `every built-in name can be heard, and each spelling leads back to its name`() {
        val spelled = WakePhrases(WakeSettings.BUILT_IN + WakeSettings.named("Otto")).spell(spelling)
        assertEquals("Radio", spelled.nameOf("HEY RADIO")?.name)
        assertEquals("CPR", spelled.nameOf("HEY SEE PEE ARE")?.name)
        assertEquals("CPR", spelled.nameOf("HAZY PR")?.name)
        assertEquals("Otto", spelled.nameOf("HEY ARDU")?.name)
        for (name in WakeSettings.BUILT_IN) assertTrue(spelled.phrases.any { spelled.nameOf(it.phrase) == name }, name.name)
    }

    @Test
    fun `the same name twice is given to the model once, as it refuses doubles`() {
        val spelled = WakePhrases(listOf(WakeName("Radio"), WakeName("radio!"), WakeName("99"))).spell(spelling)
        assertEquals(listOf("HEY RADIO", "HE RADIO"), spelled.phrases.map { it.phrase })
    }

    @Test
    fun `names survive being saved`() {
        val names = listOf(WakeName("Otto", listOf("ardu", "auto")), WakeName("Mary Lou"))
        assertEquals(names, WakeSettings.decode(WakeSettings.encode(names)))
        assertEquals(emptyList<WakeName>(), WakeSettings.decode(""))
        assertEquals("a b", WakeSettings.decode(WakeSettings.encode(listOf(WakeName("a\tb")))).single().name)
    }

    @Test
    fun `a headset or the car turns listening on, a speaker at home does not`() {
        assertTrue(Headsets.counts(listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BLUETOOTH_SCO), false))
        assertTrue(Headsets.counts(emptyList(), carMode = true))
        assertFalse(Headsets.counts(listOf(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP), false))
    }

    private val ready =
        WakePolicy.Now(
            whenToListen = WakeWhen.HEADSET,
            headsetOrCar = true,
            micAllowed = true,
            notificationShown = true,
            talking = false,
            modelReady = true,
        )

    @Test
    fun `listens only where he said, and never without its notification`() {
        assertEquals(Act.LISTEN, WakePolicy.decide(ready))
        assertEquals(Act.WAIT, WakePolicy.decide(ready.copy(headsetOrCar = false)))
        assertEquals(Act.LISTEN, WakePolicy.decide(ready.copy(headsetOrCar = false, whenToListen = WakeWhen.ALWAYS)))
        assertEquals(Act.WAIT, WakePolicy.decide(ready.copy(talking = true)))
        assertEquals(Act.STOP, WakePolicy.decide(ready.copy(whenToListen = WakeWhen.OFF)))
        assertEquals(Act.STOP, WakePolicy.decide(ready.copy(notificationShown = false)))
        assertEquals(Act.STOP, WakePolicy.decide(ready.copy(micAllowed = false)))
    }

    @Test
    fun `one odd or crowded name never costs another its place`() {
        val letters = ('A'..'Z').flatMap { a -> ('A'..'Z').map { b -> "$a$b LANE" } }
        val names = listOf(WakeName("Crowd", letters), WakeName("Q".repeat(200)), WakeName("Otto"))
        val spelled = WakePhrases(names).spell(spelling)
        assertEquals("Otto", spelled.nameOf("HEY OTTO")?.name)
        assertEquals(128, spelled.phrases.size)
        assertTrue(spelled.phrases.all { it.tokens.size <= 128 })
    }
}
