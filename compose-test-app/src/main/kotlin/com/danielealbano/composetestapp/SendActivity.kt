package com.danielealbano.composetestapp

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity

/**
 * A message field, a button labelled Send and a counter, for trying Radio's question before sending. Nothing is sent.
 *   adb shell am start -n com.danielealbano.composetestapp/.SendActivity
 *
 * `--ez moved true` moves the button down while the screen is open, and `--ez moved false` puts it back.
 */
class SendActivity : ComponentActivity() {
    private lateinit var gap: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        var sent = 0
        val counter = TextView(this).apply { text = "Sent 0 times" }
        val message = EditText(this).apply { hint = "Message" }
        gap = TextView(this)
        val send =
            Button(this).apply {
                text = "Send"
                isAllCaps = false
                setOnClickListener { counter.text = "Sent ${++sent} times" }
            }
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(PADDING, PADDING * 2, PADDING, PADDING)
                listOf(counter, message, gap, send).forEach(::addView)
            },
        )
        move(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        move(intent)
    }

    private fun move(intent: Intent) {
        gap.height = if (intent.getBooleanExtra("moved", false)) MOVED else 0
    }

    private companion object {
        const val PADDING = 64
        const val MOVED = 600
    }
}
