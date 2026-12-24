package dev.burooj.cockpitradio.command

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CommandCoreTests {
    @Test
    fun `instant commands strip filler and match obvious actions`() {
        assertEquals(InstantCommand.OpenApp("clock"), InstantCommands.match("Hey, please open the clock!"))
        assertEquals(InstantCommand.Stop, InstantCommands.match("Stop that now"))
        assertEquals(InstantCommand.SystemAction("press_home", "Home."), InstantCommands.match("go home"))
        assertEquals(InstantCommand.SystemAction("press_back", "Back."), InstantCommands.match("back please"))
        assertEquals(InstantCommand.Scroll("down"), InstantCommands.match("scroll down"))
        assertEquals(InstantCommand.Volume("up"), InstantCommands.match("turn the volume up"))
        assertEquals(InstantCommand.Volume("mute"), InstantCommands.match("mute the phone"))
        assertEquals(InstantCommand.Flashlight(true), InstantCommands.match("turn on the flashlight"))
        assertEquals(InstantCommand.Battery, InstantCommands.match("what is my battery level"))
        assertEquals(InstantCommand.SetTimer(300), InstantCommands.match("set a timer for five minutes"))
        assertEquals(InstantCommand.SetAlarm(7, 30), InstantCommands.match("set an alarm for 7 30 am"))
        assertEquals(InstantCommand.ReadNotifications("sam"), InstantCommands.match("read the message from Sam"))
        assertEquals(
            InstantCommand.ReplyNotification("sam", "I will grab milk"),
            InstantCommands.match("Reply to Sam saying I will grab milk"),
        )
        assertNull(InstantCommands.match("Write a three paragraph email and move my calendar event"))
        assertNull(InstantCommands.match("Open that thing"))
    }

    @Test
    fun `app matcher asks on two similar names and opens neither`() {
        val apps =
            listOf(
                InstalledApp("com.android.deskclock", "Clock"),
                InstalledApp("com.example.notes.work", "Work Notes"),
                InstalledApp("com.example.notes.home", "Home Notes"),
                InstalledApp("com.example.bank.alpha", "Alpha Bank"),
                InstalledApp("com.example.bank.beta", "Beta Bank"),
            )
        assertEquals(AppMatch.Single(apps[0]), AppMatcher.match("clock", apps))
        val notes = AppMatcher.match("notes", apps)
        assertTrue(notes is AppMatch.Ambiguous)
        assertEquals(2, (notes as AppMatch.Ambiguous).candidates.size)

        val banks = AppMatcher.match("bank", apps)
        assertTrue(banks is AppMatch.Ambiguous)
        assertEquals(2, (banks as AppMatch.Ambiguous).candidates.size)
    }

    @Test
    fun `screen parser handles multi-window CompactTreeFormatter header and csv bounds`() {
        val raw =
            """
            WARNING: untrusted
            screen:1080x2400 density:420 orientation:portrait
            --- window:1 type:SYSTEM pkg:com.android.systemui title:StatusBar layer:2 focused:false ---
            node_id	class	text	desc	res_id	bounds	flags
            s1	TextView	12:00			0,0,100,50	on,ena
            hierarchy:
            s1
            --- window:2 type:APPLICATION pkg:com.android.settings title:Settings activity:.Settings layer:1 focused:true ---
            node_id	class	text	desc	res_id	bounds	flags
            n1	TextView	About phone		title	40,200,900,320	on,clk,ena
            hierarchy:
            n1
            """.trimIndent()
        val snap = ScreenParser.parse(raw)
        assertEquals("com.android.settings", snap.packageName)
        assertEquals(".Settings", snap.activityName)
        assertEquals(1, snap.elements.size)
        assertEquals("n1", snap.elements[0].id)
        assertEquals(40, snap.elements[0].left)
        assertEquals(320, snap.elements[0].bottom)
    }

    @Test
    fun `screen parser strips password field text and desc completely`() {
        val raw =
            """
            note:structural-only nodes are omitted from the tree
            app:com.example.login activity:.LoginActivity
            screen:1080x2400 density:420 orientation:portrait
            node_id	class	text	desc	res_id	bounds	flags
            n1	android.widget.EditText	super-secret-password	password hint	com.example:id/pw	[10,100][900,200]	on,clk,foc,edt,ena,pwd
            n2	android.widget.Button	Sign in	Sign in button	com.example:id/btn	[10,300][400,400]	on,clk,ena
            hierarchy:
            n1
            """.trimIndent()
        val snap = ScreenParser.parse(raw)
        assertEquals("com.example.login", snap.packageName)
        assertEquals(2, snap.elements.size)
        val pw = snap.elements[0]
        assertTrue(pw.password)
        assertEquals("", pw.text)
        assertEquals("", pw.desc)
        val prompt = (Controls.on(snap).map { it.label } + Controls.otherWords(snap)).joinToString()
        assertFalse(prompt.contains("super-secret-password"))
        assertFalse(prompt.contains("password hint"))
    }

    @Test
    fun `touch arbiter ignores own gestures and ends job on user touch`() {
        var now = 1_000_000_000L
        val arbiter = TouchArbiter(nowNs = { now })
        val stops = mutableListOf<String>()
        arbiter.addListener { stops += it }

        arbiter.beginJob()
        arbiter.actionStarted(gesture = true, tNs = now)
        now += 100_000_000L
        // Own gesture during action must NOT stop job.
        assertFalse(arbiter.onUserTouch(now))
        arbiter.actionEnded(gesture = true, tNs = now)
        // Inside grace window must NOT stop job.
        now += 200_000_000L
        assertFalse(arbiter.onUserTouch(now))
        // After grace window, user touch ENDS the job immediately.
        now += 300_000_000L
        assertTrue(arbiter.onUserTouch(now))
        assertEquals(listOf("touch"), stops)
        assertFalse(arbiter.jobActive)
    }

    @Test
    fun `touch arbiter handles delayed own event timestamp`() {
        val arbiter = TouchArbiter(nowNs = { 2_000_000_000L })
        arbiter.beginJob()
        arbiter.actionStarted(gesture = true, tNs = 1_000_000_000L)
        arbiter.actionEnded(gesture = true, tNs = 1_100_000_000L)
        // Arrived late at 2000ms, but event was generated at 1150ms (inside grace).
        val ts = TouchArbiter.eventTimeNs(arrivalNs = 2_000_000_000L, uptimeNowMs = 2_000L, eventTimeMs = 1_150L)
        assertTrue(arbiter.isOwnTouch(ts))
        assertFalse(arbiter.onUserTouch(ts))
    }
}
