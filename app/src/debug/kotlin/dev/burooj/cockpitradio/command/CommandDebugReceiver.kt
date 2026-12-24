package dev.burooj.cockpitradio.command

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.burooj.cockpitradio.home.MODE_COMMAND_ID
import dev.burooj.cockpitradio.home.RadioSessionHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Debug-only receiver gated by `android.permission.DUMP` (same pattern as `AdbConfigReceiver`).
 * Never logs keys or user messages.
 */
class CommandDebugReceiver : BroadcastReceiver() {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Deps {
        fun settings(): CommandSettings

        fun providers(): ProviderChain

        fun host(): RadioSessionHost

        fun arbiter(): TouchArbiter
    }

    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, Deps::class.java)
        when (intent.action) {
            ACTION_CONFIGURE -> {
                var rejected = false
                var keyWriteFailed = false
                intent.getStringExtra("model_service_url")?.let { if (!deps.settings().setModelServiceUrl(it)) rejected = true }
                intent.getStringExtra("model_service_key")?.let { if (!deps.settings().setModelServiceKey(it)) keyWriteFailed = true }
                intent.getStringExtra("ollama_url")?.let { if (!deps.settings().setOllamaUrl(it)) rejected = true }
                intent.getStringExtra("ollama_model")?.let { deps.settings().setOllamaModel(it) }
                if (intent.hasExtra("keep_screen_text_off_hosted")) {
                    deps.settings().setKeepScreenTextOffHosted(intent.getBooleanExtra("keep_screen_text_off_hosted", false))
                }
                intent.getStringExtra("enabled_providers")?.let { csv ->
                    val ids = csv.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                    deps.settings().setEnabledProviders(ids)
                }
                intent.getStringExtra("enable_provider")?.let { id ->
                    deps.settings().setProviderEnabled(id, true)
                }
                intent.getStringExtra("disable_provider")?.let { id ->
                    deps.settings().setProviderEnabled(id, false)
                }
                deps.providers().refreshFromConfig()
                val cfg = deps.settings().current()
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        deps.providers().probeModelService()
                        Log.i(
                            TAG,
                            "configured active=${deps.providers().activeModel.value} " +
                                "enabled=${cfg.enabledProviders.joinToString(",")} " +
                                "privacy=${cfg.keepScreenTextOffHosted} hasKey=${cfg.modelServiceKey.isNotBlank()} " +
                                "urlRejected=$rejected keyWriteFailed=$keyWriteFailed",
                        )
                    } finally {
                        pending.finish()
                    }
                }
            }

            ACTION_SEND -> {
                val text = intent.getStringExtra("text") ?: return
                deps.host().sendTyped(text)
                Log.i(TAG, "sent typed command len=${text.length}")
            }

            // Presses the talk button. Always in Command mode: another one may have been left on, and Live costs money
            ACTION_TALK -> {
                deps.host().selectMode(MODE_COMMAND_ID)
                if (!deps.host().uiState.value.sessionOpen) deps.host().onTalkTapped()
            }

            ACTION_STATUS -> {
                val state = deps.host().uiState.value
                val active = deps.providers().activeModel.value
                val lastReply = state.entries.lastOrNull { it.role.name == "RADIO" }?.text.orEmpty()
                val hasQ = state.question != null
                Log.i(
                    TAG,
                    "status mode=${state.selectedModeId} phase=${state.phase} " +
                        "activeModel=$active sessionOpen=${state.sessionOpen} hasQuestion=$hasQ " +
                        "lastReplyLen=${lastReply.length} jobActive=${deps.arbiter().jobActive} " +
                        "lastStopCause=${deps.arbiter().lastStopCause}",
                )
                // Given to whoever sent the broadcast, and never logged: a question can hold his words.
                resultData =
                    JSONObject()
                        .put("open", state.sessionOpen)
                        .put("model", active)
                        .put("phase", state.phase.toString())
                        .put("doing", state.doing ?: JSONObject.NULL)
                        .put("job", deps.arbiter().jobActive)
                        .put("question", state.question?.text ?: JSONObject.NULL)
                        .put("aloud", state.question?.let { it.aloud ?: it.text } ?: JSONObject.NULL)
                        .put("options", JSONArray(state.question?.options.orEmpty().map { it.label }))
                        .toString()
            }

            ACTION_STOP -> {
                deps.host().endSession()
                Log.i(TAG, "stopped command session")
            }
        }
    }

    companion object {
        private const val TAG = "CommandDebug"
        const val ACTION_CONFIGURE = "dev.burooj.cockpitradio.command.DEBUG_CONFIGURE"
        const val ACTION_SEND = "dev.burooj.cockpitradio.command.DEBUG_SEND"
        const val ACTION_TALK = "dev.burooj.cockpitradio.command.DEBUG_TALK"
        const val ACTION_STATUS = "dev.burooj.cockpitradio.command.DEBUG_STATUS"
        const val ACTION_STOP = "dev.burooj.cockpitradio.command.DEBUG_STOP"
    }
}
