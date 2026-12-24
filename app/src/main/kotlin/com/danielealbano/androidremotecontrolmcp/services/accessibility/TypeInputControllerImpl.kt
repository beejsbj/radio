package com.danielealbano.androidremotecontrolmcp.services.accessibility

import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.SurroundingText
import dev.burooj.cockpitradio.compat.AccessibilityInputMethodCompat
import javax.inject.Inject

/**
 * Implementation of [TypeInputController] that delegates to the
 * [AccessibilityInputConnection] obtained from the [McpAccessibilityService]'s
 * [InputMethod] instance.
 *
 * All methods access the singleton [McpAccessibilityService.inputMethodInstance]
 * to get the current [AccessibilityInputConnection].
 *
 * **Threading**: The AccessibilityInputConnection is an IPC proxy managed by
 * the accessibility framework — NOT a View-bound InputConnection. Methods can
 * be called safely from any thread. If runtime testing reveals thread-safety
 * issues, the [TypeInputController] interface methods would need to be changed
 * to `suspend` to enable `withContext(Dispatchers.Main)`.
 *
 * **Concurrency**: This class is stateless and safe to call from any thread.
 * Callers must use the file-level `typeOperationMutex` in the typing tools
 * to serialize operations and prevent interleaved character commits.
 *
 * **Return values**: The underlying AccessibilityInputConnection methods return
 * `void`. The Boolean return here indicates IC availability only — NOT whether
 * the target field accepted the operation.
 */
class TypeInputControllerImpl
    @Inject
    constructor() : TypeInputController {
        override fun isReady(): Boolean =
            AccessibilityInputMethodCompat.isReady(McpAccessibilityService.inputMethodInstance)

        override fun commitText(
            text: CharSequence,
            newCursorPosition: Int,
        ): Boolean =
            AccessibilityInputMethodCompat.commitText(
                McpAccessibilityService.inputMethodInstance,
                text,
                newCursorPosition,
            )

        override fun setSelection(
            start: Int,
            end: Int,
        ): Boolean =
            AccessibilityInputMethodCompat.setSelection(McpAccessibilityService.inputMethodInstance, start, end)

        override fun getSurroundingText(
            beforeLength: Int,
            afterLength: Int,
            flags: Int,
        ): SurroundingText? =
            AccessibilityInputMethodCompat.getSurroundingText(
                McpAccessibilityService.inputMethodInstance,
                beforeLength,
                afterLength,
                flags,
            )

        override fun performContextMenuAction(id: Int): Boolean =
            AccessibilityInputMethodCompat.performContextMenuAction(McpAccessibilityService.inputMethodInstance, id)

        override fun sendKeyEvent(event: KeyEvent): Boolean =
            AccessibilityInputMethodCompat.sendKeyEvent(McpAccessibilityService.inputMethodInstance, event)

        override fun deleteSurroundingText(
            beforeLength: Int,
            afterLength: Int,
        ): Boolean =
            AccessibilityInputMethodCompat.deleteSurroundingText(
                McpAccessibilityService.inputMethodInstance,
                beforeLength,
                afterLength,
            )

        override fun isPasswordInput(): Boolean =
            AccessibilityInputMethodCompat
                .editorInputType(McpAccessibilityService.inputMethodInstance)
                ?.let(::isPasswordInputType) == true
    }

/** Whether [inputType] (an `EditorInfo.inputType`) is a text or number password input. */
internal fun isPasswordInputType(inputType: Int): Boolean {
    val variation = inputType and InputType.TYPE_MASK_VARIATION
    return when (inputType and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_TEXT -> variation in TEXT_PASSWORD_VARIATIONS
        InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        else -> false
    }
}

private val TEXT_PASSWORD_VARIATIONS =
    setOf(
        InputType.TYPE_TEXT_VARIATION_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
    )
