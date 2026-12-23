package dev.burooj.cockpitradio.compat

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.danielealbano.androidremotecontrolmcp.mcp.McpToolException
import com.danielealbano.androidremotecontrolmcp.mcp.tools.McpToolUtils
import com.danielealbano.androidremotecontrolmcp.mcp.tools.NodeResolution
import com.danielealbano.androidremotecontrolmcp.mcp.tools.NodeTarget
import com.danielealbano.androidremotecontrolmcp.mcp.tools.NodeTargetResolver
import com.danielealbano.androidremotecontrolmcp.mcp.tools.getFreshRead
import com.danielealbano.androidremotecontrolmcp.privacy.PrivacyToolGate
import com.danielealbano.androidremotecontrolmcp.services.accessibility.AccessibilityNodeCache
import com.danielealbano.androidremotecontrolmcp.services.accessibility.AccessibilityNodeData
import com.danielealbano.androidremotecontrolmcp.services.accessibility.AccessibilityServiceProvider
import com.danielealbano.androidremotecontrolmcp.services.accessibility.AccessibilityTreeParser
import com.danielealbano.androidremotecontrolmcp.services.accessibility.ActionExecutor
import com.danielealbano.androidremotecontrolmcp.services.accessibility.CachedNode
import com.danielealbano.androidremotecontrolmcp.services.accessibility.WindowData
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val TEXT_UPDATE_POLL_MS = 50L
private const val TEXT_UPDATE_MAX_MS = 500L

/**
 * Pure text-edit helpers for Android 12's `ACTION_SET_TEXT` fallback.
 */
object Android12TextEdits {
    /** Returns the real field text, ignoring placeholder text when [isShowingHintText] is true. */
    fun nodeActualText(
        isShowingHintText: Boolean,
        text: CharSequence?,
    ): String = if (isShowingHintText) "" else text?.toString().orEmpty()

    /** Appends [text] to [current]. */
    fun computeAppend(
        current: String,
        text: String,
    ): String = current + text

    /** Inserts [text] into [current] at UTF-16 [offset], failing if [offset] is past the end. */
    fun computeInsert(
        current: String,
        text: String,
        offset: Int,
        nodeId: String,
    ): String {
        if (offset < 0 || offset > current.length) {
            throw McpToolException.InvalidParams(
                "offset ($offset) exceeds text length (${current.length}) in node '$nodeId'",
            )
        }
        return current.substring(0, offset) + text + current.substring(offset)
    }

    /** Replaces the first occurrence of [search] in [current] with [newText]. */
    fun computeReplace(
        current: String,
        search: String,
        newText: String,
        nodeId: String,
    ): String {
        val index = current.indexOf(search)
        if (index == -1) {
            throw McpToolException.NodeNotFound(
                "Search text (${search.length} chars) not found in node '$nodeId'",
            )
        }
        return current.substring(0, index) + newText + current.substring(index + search.length)
    }
}

/**
 * Android 12 fallback for `type_append_text`, `type_insert_text`, `type_replace_text`, and
 * `type_clear_text`. Android 12 lacks `AccessibilityService.onCreateInputMethod()`, so we edit the
 * target or focused editable node directly with `ACTION_SET_TEXT`.
 */
object Android12TextInput {
    @Suppress("LongParameterList")
    suspend fun appendText(
        target: NodeTarget,
        text: String,
        treeParser: AccessibilityTreeParser,
        actionExecutor: ActionExecutor,
        accessibilityServiceProvider: AccessibilityServiceProvider,
        nodeCache: AccessibilityNodeCache,
        privacyToolGate: PrivacyToolGate,
        targetResolver: NodeTargetResolver,
        mutex: Mutex? = null,
    ): CallToolResult =
        edit(
            target = target,
            treeParser = treeParser,
            actionExecutor = actionExecutor,
            accessibilityServiceProvider = accessibilityServiceProvider,
            nodeCache = nodeCache,
            privacyToolGate = privacyToolGate,
            targetResolver = targetResolver,
            allowMaskedPassword = false,
            computeNext = { current, _ -> Android12TextEdits.computeAppend(current, text) },
            summary = { nodeId -> "Typed ${text.length} characters at end of node '$nodeId'" },
            mutex = mutex,
        )

    @Suppress("LongParameterList")
    suspend fun insertText(
        target: NodeTarget,
        text: String,
        offset: Int,
        treeParser: AccessibilityTreeParser,
        actionExecutor: ActionExecutor,
        accessibilityServiceProvider: AccessibilityServiceProvider,
        nodeCache: AccessibilityNodeCache,
        privacyToolGate: PrivacyToolGate,
        targetResolver: NodeTargetResolver,
        mutex: Mutex? = null,
    ): CallToolResult =
        edit(
            target = target,
            treeParser = treeParser,
            actionExecutor = actionExecutor,
            accessibilityServiceProvider = accessibilityServiceProvider,
            nodeCache = nodeCache,
            privacyToolGate = privacyToolGate,
            targetResolver = targetResolver,
            allowMaskedPassword = false,
            computeNext = { current, nodeId -> Android12TextEdits.computeInsert(current, text, offset, nodeId) },
            summary = { nodeId -> "Typed ${text.length} characters at offset $offset in node '$nodeId'" },
            mutex = mutex,
        )

    @Suppress("LongParameterList")
    suspend fun replaceText(
        target: NodeTarget,
        search: String,
        newText: String,
        treeParser: AccessibilityTreeParser,
        actionExecutor: ActionExecutor,
        accessibilityServiceProvider: AccessibilityServiceProvider,
        nodeCache: AccessibilityNodeCache,
        privacyToolGate: PrivacyToolGate,
        targetResolver: NodeTargetResolver,
        mutex: Mutex? = null,
    ): CallToolResult =
        edit(
            target = target,
            treeParser = treeParser,
            actionExecutor = actionExecutor,
            accessibilityServiceProvider = accessibilityServiceProvider,
            nodeCache = nodeCache,
            privacyToolGate = privacyToolGate,
            targetResolver = targetResolver,
            allowMaskedPassword = false,
            computeNext = { current, nodeId -> Android12TextEdits.computeReplace(current, search, newText, nodeId) },
            summary = { nodeId ->
                "Replaced ${search.length} characters with ${newText.length} characters in node '$nodeId'"
            },
            mutex = mutex,
        )

    @Suppress("LongParameterList")
    suspend fun clearText(
        target: NodeTarget,
        treeParser: AccessibilityTreeParser,
        actionExecutor: ActionExecutor,
        accessibilityServiceProvider: AccessibilityServiceProvider,
        nodeCache: AccessibilityNodeCache,
        privacyToolGate: PrivacyToolGate,
        targetResolver: NodeTargetResolver,
        mutex: Mutex? = null,
    ): CallToolResult =
        edit(
            target = target,
            treeParser = treeParser,
            actionExecutor = actionExecutor,
            accessibilityServiceProvider = accessibilityServiceProvider,
            nodeCache = nodeCache,
            privacyToolGate = privacyToolGate,
            targetResolver = targetResolver,
            allowMaskedPassword = true,
            computeNext = { _, _ -> "" },
            summary = { nodeId -> "Text cleared from node '$nodeId'" },
            skipIfUnchanged = true,
            mutex = mutex,
        )

    private data class EditableTarget(
        val nodeId: String,
        val node: AccessibilityNodeInfo,
        val owned: Boolean,
    )

    @Suppress("LongParameterList")
    private suspend fun edit(
        target: NodeTarget,
        treeParser: AccessibilityTreeParser,
        actionExecutor: ActionExecutor,
        accessibilityServiceProvider: AccessibilityServiceProvider,
        nodeCache: AccessibilityNodeCache,
        privacyToolGate: PrivacyToolGate,
        targetResolver: NodeTargetResolver,
        allowMaskedPassword: Boolean,
        computeNext: (current: String, nodeId: String) -> String,
        summary: (nodeId: String) -> String,
        skipIfUnchanged: Boolean = false,
        mutex: Mutex? = null,
    ): CallToolResult =
        if (mutex != null) {
            mutex.withLock {
                editLocked(
                    target, treeParser, actionExecutor, accessibilityServiceProvider, nodeCache,
                    privacyToolGate, targetResolver, allowMaskedPassword, computeNext, summary, skipIfUnchanged,
                )
            }
        } else {
            editLocked(
                target, treeParser, actionExecutor, accessibilityServiceProvider, nodeCache,
                privacyToolGate, targetResolver, allowMaskedPassword, computeNext, summary, skipIfUnchanged,
            )
        }

    @Suppress("LongParameterList", "ReturnCount")
    private suspend fun editLocked(
        target: NodeTarget,
        treeParser: AccessibilityTreeParser,
        actionExecutor: ActionExecutor,
        accessibilityServiceProvider: AccessibilityServiceProvider,
        nodeCache: AccessibilityNodeCache,
        privacyToolGate: PrivacyToolGate,
        targetResolver: NodeTargetResolver,
        allowMaskedPassword: Boolean,
        computeNext: (current: String, nodeId: String) -> String,
        summary: (nodeId: String) -> String,
        skipIfUnchanged: Boolean,
    ): CallToolResult {
        val (result, readNodes) = getFreshRead(treeParser, accessibilityServiceProvider, nodeCache)
        val nodeId =
            when (val resolution = targetResolver.resolve(target, result.windows)) {
                is NodeResolution.Resolved -> resolution.nodeId
                is NodeResolution.Ambiguous -> return resolution.result
            }
        val editableTarget = resolveEditableNode(nodeId, result.windows, readNodes)
        val (fieldNodeId, editableNode) = editableTarget.nodeId to editableTarget.node
        try {
            editableNode.refresh()
            val isPassword = editableNode.isPassword
            val current = Android12TextEdits.nodeActualText(editableNode.isShowingHintText, editableNode.text)

            if (!allowMaskedPassword && isPassword && current.isNotEmpty()) {
                throw McpToolException.ActionFailed(
                    "Cannot preserve existing masked password text in node '$nodeId' on Android 12 " +
                        "(ACTION_SET_TEXT replaces the whole field). Clear the field first or use set_text.",
                )
            }

            val next = computeNext(current, nodeId)
            if (skipIfUnchanged && next == current) {
                return McpToolUtils.untrustedTextResult(
                    "${summary(nodeId)}.\nField content: ",
                )
            }

            val args =
                Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next)
                }
            val accepted = editableNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (!accepted) {
                throw McpToolException.ActionFailed(
                    "Field (node '$nodeId') refused text change (ACTION_SET_TEXT returned false) on Android 12.",
                )
            }

            val readBack = pollReadBack(editableNode, current, next, isPassword)
            if (!isPassword && next != current && readBack == current) {
                throw McpToolException.ActionFailed(
                    "Field (node '$nodeId') did not accept the text change on Android 12; " +
                        "content remained unchanged.",
                )
            }

            val redacted = privacyToolGate.nodeText(result.windows, readBack, fieldNodeId, isPassword)
            return McpToolUtils.untrustedTextResult(
                "${summary(nodeId)} (Android 12 ACTION_SET_TEXT fallback).\nField content: $redacted",
            )
        } finally {
            if (editableTarget.owned) {
                @Suppress("DEPRECATION")
                editableNode.recycle()
            }
        }
    }

    private fun resolveEditableNode(
        nodeId: String,
        windows: List<WindowData>,
        readNodes: Map<String, CachedNode>,
    ): EditableTarget {
        val targetData = windows.firstNotNullOfOrNull { findNode(it.tree, nodeId) }
        val directEditable = targetData?.let(::firstEditable)
        if (directEditable != null) {
            val cached = readNodes[directEditable.id]?.node
            if (cached != null) return EditableTarget(directEditable.id, cached, owned = false)
        }
        throw McpToolException.ActionFailed(
            "Target node '$nodeId' is not an editable text field and contains no editable field on Android 12.",
        )
    }

    private suspend fun pollReadBack(
        node: AccessibilityNodeInfo,
        previous: String,
        expected: String,
        isPassword: Boolean,
    ): String {
        val deadline = System.currentTimeMillis() + TEXT_UPDATE_MAX_MS
        node.refresh()
        var current = Android12TextEdits.nodeActualText(node.isShowingHintText, node.text)
        while (!isPassword && current != expected && current == previous && System.currentTimeMillis() < deadline) {
            delay(TEXT_UPDATE_POLL_MS)
            node.refresh()
            current = Android12TextEdits.nodeActualText(node.isShowingHintText, node.text)
        }
        return current
    }

    private fun findNode(
        node: AccessibilityNodeData,
        nodeId: String,
    ): AccessibilityNodeData? {
        if (node.id == nodeId) return node
        return node.children.firstNotNullOfOrNull { findNode(it, nodeId) }
    }

    private fun firstEditable(node: AccessibilityNodeData): AccessibilityNodeData? =
        if (node.editable) node else node.children.firstNotNullOfOrNull(::firstEditable)
}
