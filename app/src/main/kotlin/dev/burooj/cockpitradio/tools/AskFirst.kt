package dev.burooj.cockpitradio.tools

import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.core.content.edit
import com.danielealbano.androidremotecontrolmcp.R

private const val KEY = "ask_first"

/** The one setting for the question before sending, buying or deleting. On unless he turns it off. */
class AskFirst(
    context: Context,
) {
    private val settings = context.getSharedPreferences("radio", Context.MODE_PRIVATE)

    var on: Boolean
        get() = settings.getBoolean(KEY, true)
        set(value) = settings.edit { putBoolean(KEY, value) }
}

/** The switch, shown above the list of tools in Settings. */
@Composable
fun AskFirstRow() {
    val context = LocalContext.current
    val setting = remember { AskFirst(context) }
    var on by remember { mutableStateOf(setting.on) }
    ListItem(
        headlineContent = { Text(stringResource(R.string.radio_ask_first)) },
        supportingContent = { Text(stringResource(R.string.radio_ask_first_about)) },
        trailingContent = { Switch(checked = on, onCheckedChange = null) },
        modifier =
            Modifier.fillMaxWidth().toggleable(value = on, role = Role.Switch) {
                on = it
                setting.on = it
            },
    )
}
