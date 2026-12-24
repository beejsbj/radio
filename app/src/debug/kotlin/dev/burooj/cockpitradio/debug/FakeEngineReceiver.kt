package dev.burooj.cockpitradio.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import dagger.hilt.android.AndroidEntryPoint
import dev.burooj.cockpitradio.contract.PhoneTools
import dev.burooj.cockpitradio.contract.ToolCall
import dev.burooj.cockpitradio.contract.ToolResult
import dev.burooj.cockpitradio.contract.result
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import javax.inject.Inject

private const val TAG = "RadioFakeEngine"
private const val MOST_LOGGED = 1_500

/**
 * Debug only: calls [PhoneTools] as an engine inside the app does, for trying tools from a computer. Only the adb shell
 * may send to it, as with `E2EConfigReceiver`. Results go to logcat under [TAG], or privately to `filesDir/<out_file>`
 * when `--es out_file <name.json>` is given.
 *
 *     adb shell am broadcast -n dev.burooj.cockpitradio/dev.burooj.cockpitradio.debug.FakeEngineReceiver \
 *       --es id one --es tool open_app --es args <base64 of the JSON arguments>
 *
 * `--es cancel one` stops that call. Without a tool it lists what is available.
 */
@AndroidEntryPoint
class FakeEngineReceiver : BroadcastReceiver() {
    @Inject
    lateinit var tools: PhoneTools

    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        intent.getStringExtra("cancel")?.let {
            Log.i(TAG, "cancel $it")
            return tools.cancel(it)
        }
        val tool =
            intent.getStringExtra("tool") ?: run {
                val groups = tools.available.value.groupBy({ it.group }, { it.name })
                Log.i(TAG, "${groups.values.sumOf { it.size }} tools")
                return groups.forEach { (group, names) -> Log.i(TAG, "$group: ${names.joinToString(" ")}") }
            }
        val args =
            intent.getStringExtra("args")?.let { Json.parseToJsonElement(String(Base64.decode(it, Base64.DEFAULT))).jsonObject }
        val call = ToolCall(intent.getStringExtra("id") ?: "call-${System.nanoTime()}", tool, args ?: JsonObject(emptyMap()))
        val outName =
            intent.getStringExtra("out_file")?.let { raw ->
                File(raw).name.takeIf { it.isNotBlank() && it == raw && it.endsWith(".json") }
            }
        val appContext = context.applicationContext
        Log.i(TAG, "${call.callId} $tool started")
        scope.launch {
            val result = tools.result(call)
            if (outName != null) {
                writeResultFile(File(appContext.filesDir, outName), call, result)
                Log.i(TAG, "${call.callId} $tool finished status=${statusOf(result)}")
            } else {
                Log.i(TAG, "${call.callId} $tool $result".take(MOST_LOGGED))
            }
        }
    }

    private fun statusOf(result: ToolResult): String =
        when (result) {
            is ToolResult.Done -> "done"
            is ToolResult.Failed -> "failed"
            ToolResult.Declined -> "declined"
            is ToolResult.Cancelled -> "cancelled"
        }

    private fun writeResultFile(
        target: File,
        call: ToolCall,
        result: ToolResult,
    ) {
        val payload =
            buildJsonObject {
                put("callId", call.callId)
                put("tool", call.name)
                put("status", statusOf(result))
                when (result) {
                    is ToolResult.Done -> {
                        put("text", result.text)
                    }

                    is ToolResult.Failed -> {
                        put("kind", result.failure.kind.name)
                        put("error", result.failure.message)
                    }

                    ToolResult.Declined -> {
                        Unit
                    }

                    is ToolResult.Cancelled -> {
                        put("mayHaveActed", result.mayHaveActed)
                    }
                }
            }
        target.writeText(payload.toString())
    }

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
