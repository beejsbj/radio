package dev.burooj.cockpitradio.push

import android.content.Context
import android.widget.Toast
import dev.burooj.cockpitradio.RadioGraph
import dev.burooj.cockpitradio.backend.Bot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Does what the setup screen's buttons ask, on this phone. [changed] asks the screen to read the state again. */
class SetupController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val requestPermission: () -> Unit,
    private val changed: () -> Unit,
    private val finished: () -> Unit,
    private val firstBot: () -> Bot? = { null },
) : SetupActions {
    private val settings = PushSettings(context)
    private val links = SettingsLinks(context)

    private fun open(link: SettingsLinks.Link) {
        val opening = links.open(link)
        val words = when (opening) {
            SettingsLinks.Opening.Opened -> null
            SettingsLinks.Opening.OwnSettings -> links.hint(link, opening)
            SettingsLinks.Opening.Failed -> "This phone has no such screen. Look for: ${link.fallback}"
        }
        if (words != null) Toast.makeText(context, words, Toast.LENGTH_LONG).show()
    }

    override fun allowNotifications() = requestPermission()

    override fun useNtfy() {
        PushSetup.useNtfy(context)
        changed()
    }

    override fun openRadioBattery() = open(links.batteryOptimisation())
    override fun openRadioApp() = open(links.appDetails())
    override fun openNtfyApp() = open(links.distributorApp(NTFY_PACKAGE))
    override fun openNeverSleeping() = open(links.samsungNeverSleeping())

    override fun setQuiet(quiet: Boolean) {
        settings.quiet = quiet
        changed()
    }

    override fun sendTest() {
        scope.launch {
            val bot = firstBot()
            val payload = PushSetup.testPayload(bot)
            val faces = BotFaces(context)
            ReplyNotifier(context, settings).showReply(payload, bot, faces.face(payload.botId, bot))
        }
    }

    override fun done() {
        settings.setupDone = true
        // Registration may be owed from before the backend was reachable.
        if (settings.registrationOwed) PushRegistrationWork.schedule(context)
        finished()
    }
}
