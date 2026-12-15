package dev.burooj.cockpitradio.calling

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import dev.burooj.cockpitradio.voice.OwnVoiceProfile
import dev.burooj.cockpitradio.wake.QuickStart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

/**
 * T-347 item 1: a proof call that plays a synthetic voice in place of the microphone may skip the own-voice gate,
 * which otherwise hears that voice as someone else's. Only such a call, only in a debug build, and only from a shell:
 * a call on the real microphone keeps the gate whatever its intent says.
 */
@RunWith(RobolectricTestRunner::class)
// Robolectric runs API 35 and later only on Java 21; the build uses JDK 17.
@Config(sdk = [34])
class ProofOwnVoiceTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val print = OwnVoiceProfile("redimnet2-b6", 2, listOf(0.6f, 0.8f), enrolledAt = 1L, speechSeconds = 30f)
    private val wavs = listOf(File("files/proof/a.wav"))

    private fun proof(debug: Boolean = true, files: List<File>? = wavs, skipAsked: Boolean = true) =
        CallService.Proof.of(debug = debug, files = files, handsFree = false, feedback = false, skipOwnVoiceAsked = skipAsked, startedLocked = true)

    // PR #50 round 1 (Opus 3): the phone runs a debug build, so "debug only" guards little day to day. What keeps the
    // skip safe is that a call without the gate hears only files and sends nothing: every way of building one.
    @Test
    fun `a call that skips the gate reads files and is a dry run, however it was asked for`() {
        for (debug in listOf(true, false)) for (files in listOf(wavs, emptyList(), null)) for (asked in listOf(true, false))
            for (handsFree in listOf(true, false)) for (feedback in listOf(true, false)) for (locked in listOf(true, false))
            for (reply in listOf(null, "a proof reply")) {
                val proof = CallService.Proof.of(debug, files, handsFree, feedback, asked, locked, reply)
                if (proof.skipsOwnVoice) {
                    assertTrue("$debug $files $asked $reply: a call without the gate reads files", proof.files != null)
                    assertTrue("$debug $files $asked $reply: a call without the gate is a dry run", proof.dryRun)
                }
            }
        assertTrue("the case that skips is among them", proof().skipsOwnVoice)
    }

    @Test
    fun `a call on the microphone is not a dry run`() {
        assertFalse(proof(files = null).dryRun)
        assertTrue(proof(files = wavs).dryRun)
    }

    // T-217's proof reply (merged from main): a microphone call whose bot's reply is the proof's own is a dry run too,
    // and a reply alone never skips the gate.
    @Test
    fun `a proof reply makes a dry run, and never skips the gate`() {
        val proof = CallService.Proof.of(debug = true, files = null, handsFree = true, feedback = false, skipOwnVoiceAsked = true,
            startedLocked = true, reply = "Monday is sunny.")
        assertTrue(proof.dryRun)
        assertFalse(proof.skipsOwnVoice)
        assertSame(print, proof.ownVoice(print))
    }

    @Test
    fun `a debug proof_audio call asked to skip the gate runs without the voice print`() {
        val proof = proof()
        assertTrue(proof.skipsOwnVoice)
        assertNull(proof.ownVoice(print))
    }

    @Test
    fun `a call on the real microphone keeps the gate, whatever the extra says`() {
        val proof = proof(files = null)
        assertFalse(proof.skipsOwnVoice)
        assertSame(print, proof.ownVoice(print))
    }

    @Test
    fun `a release build keeps the gate, even for a proof_audio call`() {
        val proof = proof(debug = false)
        assertFalse(proof.skipsOwnVoice)
        assertSame(print, proof.ownVoice(print))
    }

    @Test
    fun `a proof_audio call not asked to skip keeps the gate`() {
        assertSame(print, proof(skipAsked = false).ownVoice(print))
    }

    // The ways in another app or a stranger can reach: none of them passes a proof extra on to the call.
    private val proofExtras = Intent()
        .putExtra(CallService.EXTRA_PROOF_AUDIO, "proof")
        .putExtra(CallService.EXTRA_PROOF_SKIP_OWN_VOICE, true)

    private fun assertNoProofExtras(started: Intent) {
        assertEquals(CallService.ACTION_START, started.action)
        assertFalse("proof_audio passed on", started.hasExtra(CallService.EXTRA_PROOF_AUDIO))
        assertFalse("the gate skip passed on", started.hasExtra(CallService.EXTRA_PROOF_SKIP_OWN_VOICE))
    }

    @Test
    fun `the exported assist entry passes no proof extra on to the call`() {
        shadowOf(context.getSystemService(RoleManager::class.java)).addHeldRole(RoleManager.ROLE_ASSISTANT)
        val assist = Intent(proofExtras).setAction(Intent.ACTION_ASSIST).setClassName(context, StartCallActivity::class.java.name)

        Robolectric.buildActivity(StartCallActivity::class.java, assist).setup()

        assertNoProofExtras(shadowOf(context as android.app.Application).nextStartedService)
    }

    @Test
    fun `the tile's entry passes no proof extra on to the call`() {
        val tile = Intent(proofExtras).setClassName(context, TileStartActivity::class.java.name)

        Robolectric.buildActivity(TileStartActivity::class.java, tile).setup()

        assertNoProofExtras(shadowOf(context as android.app.Application).nextStartedService)
    }

    @Test
    fun `the lock-screen button's call carries no proof extra`() {
        val sent = shadowOf(QuickStart.notification(context, "Ready").actions.single().actionIntent).savedIntent
        assertNoProofExtras(sent)
    }

    @Test
    fun `in a debug build the call service is reachable from outside only with DUMP, which a shell holds and an app cannot`() {
        val info = context.packageManager.getServiceInfo(ComponentName(context, CallService::class.java), 0)
        assertEquals("android.permission.DUMP", info.permission)
    }

    @Test
    fun `in a release build the call service is not exported at all`() {
        // The main manifest is the release build's: only the debug manifest exports the service.
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val service = Regex("""<service\s[^>]*android:name="\.calling\.CallService"[^>]*>""").find(manifest)?.value
        assertTrue("the main manifest declares the call service", service != null)
        assertTrue(service, service!!.contains("""android:exported="false""""))
    }
}
