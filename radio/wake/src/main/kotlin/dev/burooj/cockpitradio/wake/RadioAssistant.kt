package dev.burooj.cockpitradio.wake

import android.content.Context
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import dagger.hilt.EntryPoints

/**
 * Radio as the phone's assistant, if he picks it in Android's settings. Android 14 and later let only the assistant open
 * the microphone after a restart without a tap, so this starts [WakeService] as soon as Android is ready.
 *
 * The shape comes from hermes-relay's `assistant/HermesVoiceInteractionService.kt`.
 */
class RadioAssistantService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        WakeService.start(this)
    }
}

/** The assistant gesture or button: the same as saying "Hey Radio". */
class RadioAssistantSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = Session(this)

    private class Session(
        context: Context,
    ) : VoiceInteractionSession(context) {
        override fun onShow(
            args: Bundle?,
            showFlags: Int,
        ) {
            super.onShow(args, showFlags)
            EntryPoints.get(context.applicationContext, WakeParts::class.java).target().woken(WakeSettings.BUILT_IN.first().name)
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let(::startAssistantActivity)
            hide()
        }
    }
}
