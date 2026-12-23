package dev.burooj.cockpitradio.tools

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.danielealbano.androidremotecontrolmcp.data.model.ToolPermissionsConfig
import com.danielealbano.androidremotecontrolmcp.mcp.McpToolException
import com.danielealbano.androidremotecontrolmcp.mcp.tools.LoggedToolRegistrar
import com.danielealbano.androidremotecontrolmcp.mcp.tools.McpToolUtils
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val NAME = "get_battery"
private const val PERCENT = 100
private const val TENTHS = 10.0

internal fun registerBatteryTool(
    registrar: LoggedToolRegistrar,
    context: Context,
    toolNamePrefix: String,
    perms: ToolPermissionsConfig,
) {
    if (!perms.isToolEnabled(NAME)) return
    registrar.addTool(
        toolName = NAME,
        name = "$toolNamePrefix$NAME",
        description = "Returns the phone's battery level in percent, whether it is charging and from what, and its temperature.",
        inputSchema = ToolSchema(properties = buildJsonObject { }, required = emptyList()),
    ) {
        // A sticky broadcast: this only reads the last one
        val battery =
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: throw McpToolException.ActionFailed("The battery could not be read")
        McpToolUtils.textResult(describe(battery))
    }
}

private fun describe(battery: Intent): String {
    fun read(name: String) = battery.getIntExtra(name, -1)
    val status = read(BatteryManager.EXTRA_STATUS)
    return buildJsonObject {
        put("percent", read(BatteryManager.EXTRA_LEVEL) * PERCENT / read(BatteryManager.EXTRA_SCALE).coerceAtLeast(1))
        put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING)
        put("full", status == BatteryManager.BATTERY_STATUS_FULL)
        put(
            "plugged_into",
            when (read(BatteryManager.EXTRA_PLUGGED)) {
                0 -> "nothing"
                BatteryManager.BATTERY_PLUGGED_AC -> "charger"
                BatteryManager.BATTERY_PLUGGED_USB -> "usb"
                BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
                else -> "unknown"
            },
        )
        put("temperature_celsius", read(BatteryManager.EXTRA_TEMPERATURE) / TENTHS)
    }.toString()
}
