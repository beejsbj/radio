package dev.burooj.cockpitradio.compat

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.annotation.SuppressLint
import android.view.KeyEvent
import android.view.inputmethod.SurroundingText

/**
 * Isolates Android 13's `android.accessibilityservice.InputMethod` and
 * `AccessibilityInputConnection` APIs so Android 12 never loads or invokes them.
 */
@SuppressLint("NewApi")
class McpInputMethodCompat(
    service: AccessibilityService,
) : InputMethod(service)

/**
 * Safe wrappers over [McpInputMethodCompat]. Every function checks [isAndroid12] before touching
 * API 33 `InputMethod` methods.
 */
@SuppressLint("NewApi")
object AccessibilityInputMethodCompat {
    private fun asInputMethod(instance: Any?): InputMethod? =
        if (isAndroid12()) null else instance as? InputMethod

    private fun connection(instance: Any?) = asInputMethod(instance)?.currentInputConnection

    fun isReady(instance: Any?): Boolean =
        asInputMethod(instance)?.currentInputStarted == true &&
            connection(instance) != null

    fun commitText(
        instance: Any?,
        text: CharSequence,
        newCursorPosition: Int,
    ): Boolean {
        val ic = connection(instance) ?: return false
        ic.commitText(text, newCursorPosition, null)
        return true
    }

    fun setSelection(
        instance: Any?,
        start: Int,
        end: Int,
    ): Boolean {
        val ic = connection(instance) ?: return false
        ic.setSelection(start, end)
        return true
    }

    fun getSurroundingText(
        instance: Any?,
        beforeLength: Int,
        afterLength: Int,
        flags: Int,
    ): SurroundingText? = connection(instance)?.getSurroundingText(beforeLength, afterLength, flags)

    fun performContextMenuAction(
        instance: Any?,
        id: Int,
    ): Boolean {
        val ic = connection(instance) ?: return false
        ic.performContextMenuAction(id)
        return true
    }

    fun sendKeyEvent(
        instance: Any?,
        event: KeyEvent,
    ): Boolean {
        val ic = connection(instance) ?: return false
        ic.sendKeyEvent(event)
        return true
    }

    fun deleteSurroundingText(
        instance: Any?,
        beforeLength: Int,
        afterLength: Int,
    ): Boolean {
        val ic = connection(instance) ?: return false
        ic.deleteSurroundingText(beforeLength, afterLength)
        return true
    }

    fun editorInputType(instance: Any?): Int? = asInputMethod(instance)?.currentInputEditorInfo?.inputType
}
