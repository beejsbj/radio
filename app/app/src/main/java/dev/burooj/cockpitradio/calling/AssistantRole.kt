package dev.burooj.cockpitradio.calling

import android.app.role.RoleManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings

/**
 * Radio as Android's default digital assistant (T-220; spec user story 4). Radio never asks for it on its
 * own: the Feel page offers a button, and Burooj chooses.
 *
 * Android does not let an app request the assistant role with the role dialog (`requestable="false"` in
 * the system's roles.xml), so the button opens the system's "Default digital assistant app" screen, where
 * Burooj picks Radio. [isHeld] reads the role back.
 */
object AssistantRole {
    /** Whether Radio holds the assistant role now. */
    fun isHeld(context: Context): Boolean =
        context.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true

    /** Open the screen where the default assistant is chosen; falls back to the default apps list. */
    fun openChooser(context: Context) {
        for (action in listOf(Settings.ACTION_VOICE_INPUT_SETTINGS, Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) {
            try {
                context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (_: ActivityNotFoundException) {
                // Try the next screen.
            }
        }
    }
}
