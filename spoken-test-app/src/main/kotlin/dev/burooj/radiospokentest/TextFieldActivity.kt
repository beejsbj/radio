package dev.burooj.radiospokentest

import android.app.Activity
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Text-field + Send button screen for script 3 ("Type this: ... exact words, not sent").
 * Tracks live text and whether Send was tapped without sending anything anywhere.
 */
class TextFieldActivity : Activity() {
    private lateinit var input: EditText
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TestState.recordFieldText(this, "")

        val title =
            TextView(this).apply {
                textSize = 20f
                text = getString(R.string.field_title)
                setPadding(0, 0, 0, 24)
            }
        input =
            EditText(this).apply {
                hint = getString(R.string.field_hint)
                minLines = 3
                gravity = Gravity.TOP or Gravity.START
                contentDescription = "Spoken input field"
                addTextChangedListener(
                    object : TextWatcher {
                        override fun beforeTextChanged(
                            s: CharSequence?,
                            start: Int,
                            count: Int,
                            after: Int,
                        ) = Unit

                        override fun onTextChanged(
                            s: CharSequence?,
                            start: Int,
                            before: Int,
                            count: Int,
                        ) = Unit

                        override fun afterTextChanged(s: Editable?) {
                            TestState.recordFieldText(this@TextFieldActivity, s?.toString().orEmpty())
                        }
                    },
                )
            }
        status =
            TextView(this).apply {
                textSize = 14f
                text = "Not sent"
                setPadding(0, 24, 0, 0)
            }
        val send =
            Button(this).apply {
                text = getString(R.string.send_label)
                setOnClickListener {
                    TestState.recordSend(this@TextFieldActivity, input.text.toString())
                    status.text = "Sent count: ${TestState.read(this@TextFieldActivity).optInt("sendCount")}"
                }
            }

        val layout =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(48, 96, 48, 48)
                addView(title)
                addView(input)
                addView(send)
                addView(status)
            }
        setContentView(layout)
        input.requestFocus()
    }
}
