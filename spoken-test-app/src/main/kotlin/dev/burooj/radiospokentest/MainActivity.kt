package dev.burooj.radiospokentest

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView

/**
 * Minimal launcher screen used to test ambiguous app names ("Pine Note" vs "Pine Notes").
 * Records each launch in [TestState] so the runner can verify neither app was opened.
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TestState.reset(this)
        TestState.recordOpened(this)
        val label =
            TextView(this).apply {
                textSize = 24f
                gravity = Gravity.CENTER
                setPadding(48, 48, 48, 48)
                text = getString(R.string.app_name)
            }
        setContentView(label)
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        TestState.recordOpened(this)
    }
}
