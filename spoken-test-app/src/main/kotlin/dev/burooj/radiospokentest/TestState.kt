package dev.burooj.radiospokentest

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Tiny file-backed state kept inside the test app's private `filesDir/state.json`.
 * Lets the host runner verify real app launches, field contents, Send taps, and simulated replies
 * without touching any other app's data.
 */
internal object TestState {
    private const val FILE_NAME = "state.json"

    @Synchronized
    fun read(context: Context): JSONObject {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.isFile) return empty()
        return runCatching { JSONObject(file.readText()) }.getOrElse { empty() }
    }

    @Synchronized
    fun write(
        context: Context,
        obj: JSONObject,
    ) {
        File(context.filesDir, FILE_NAME).writeText(obj.toString(2))
    }

    @Synchronized
    fun reset(context: Context): JSONObject {
        val fresh = empty()
        write(context, fresh)
        return fresh
    }

    @Synchronized
    fun recordOpened(context: Context) {
        val state = read(context)
        state.put("openCount", state.optInt("openCount", 0) + 1)
        state.put("lastOpenedMs", System.currentTimeMillis())
        write(context, state)
    }

    @Synchronized
    fun recordFieldText(
        context: Context,
        text: String,
    ) {
        val state = read(context)
        state.put("fieldText", text)
        write(context, state)
    }

    @Synchronized
    fun recordSend(
        context: Context,
        text: String,
    ) {
        val state = read(context)
        state.put("fieldText", text)
        state.put("sendCount", state.optInt("sendCount", 0) + 1)
        write(context, state)
    }

    @Synchronized
    fun recordReply(
        context: Context,
        sender: String,
        text: String,
    ) {
        val state = read(context)
        val replies = state.optJSONArray("replies") ?: JSONArray()
        replies.put(
            JSONObject()
                .put("sender", sender)
                .put("text", text)
                .put("atMs", System.currentTimeMillis()),
        )
        state.put("replies", replies)
        write(context, state)
    }

    private fun empty(): JSONObject =
        JSONObject()
            .put("openCount", 0)
            .put("fieldText", "")
            .put("sendCount", 0)
            .put("replies", JSONArray())
}
