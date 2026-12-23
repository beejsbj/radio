package dev.burooj.cockpitradio.tools

import com.danielealbano.androidremotecontrolmcp.R
import com.danielealbano.androidremotecontrolmcp.mcp.tools.ALL_TOOL_CATEGORIES

internal const val SHELL = "shell"

/** Named by what they are for. A tool nobody placed is in "other", never lost. */
private val GROUP_OF_CATEGORY =
    mapOf(
        R.string.mcp_tools_category_screen to "screen",
        R.string.mcp_tools_category_system to "system",
        R.string.mcp_tools_category_touch to "touch",
        R.string.mcp_tools_category_gestures to "touch",
        R.string.mcp_tools_category_node_actions to "touch",
        R.string.mcp_tools_category_text_input to "typing",
        R.string.mcp_tools_category_file_operations to "files",
        R.string.mcp_tools_category_sharing to "files",
        R.string.mcp_tools_category_app_management to "apps",
        R.string.mcp_tools_category_intent to "apps",
        R.string.mcp_tools_category_camera to "camera",
        R.string.mcp_tools_category_notifications to "notifications",
        R.string.mcp_tools_category_location to "location",
        R.string.mcp_tools_category_shell to SHELL,
        R.string.mcp_tools_category_contacts to "contacts",
        R.string.mcp_tools_category_calls to "phone",
        R.string.mcp_tools_category_sms to "messages",
        R.string.mcp_tools_category_calendar to "calendar",
    )

/** Where upstream's own category isn't the useful one. */
private val MOVED =
    mapOf(
        "find_nodes" to "screen",
        "get_node_details" to "screen",
        "wait_for_node" to "screen",
        "wait_for_idle" to "screen",
        "get_clipboard" to "typing",
        "set_clipboard" to "typing",
        "dismiss_keyboard" to "typing",
    )

private val GROUPS: Map<String, String> by lazy {
    ALL_TOOL_CATEGORIES
        .flatMap { category -> category.tools.map { it.toolName to (GROUP_OF_CATEGORY[category.header] ?: "other") } }
        .toMap() + MOVED
}

internal fun groupOf(tool: String): String =
    if (tool.startsWith("shell_") || tool.startsWith("termux_")) SHELL else GROUPS[tool] ?: "other"
