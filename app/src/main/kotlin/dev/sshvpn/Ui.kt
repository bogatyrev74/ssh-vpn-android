package dev.sshvpn

import android.app.Activity
import android.content.Context
import android.os.Build
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Small helpers shared by the screens, which are built in code. */
fun Context.column() = LinearLayout(this).apply {
    val pad = (16 * resources.displayMetrics.density).toInt()
    orientation = LinearLayout.VERTICAL
    setPadding(pad, pad, pad, pad)
}

fun LinearLayout.label(text: String, size: Float = 16f) = TextView(context).also {
    it.text = text
    it.textSize = size
    addView(it)
}

fun LinearLayout.button(text: String, action: () -> Unit) = Button(context).also {
    it.text = text
    it.setOnClickListener { action() }
    addView(it)
}

fun LinearLayout.field(hint: Int, type: Int, value: String?) = EditText(context).also {
    it.setHint(hint)
    it.inputType = type
    it.setText(value.orEmpty())
    it.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    addView(it)
}

/** Shows [content] scrollable and clear of the system bars and the keyboard. */
fun Activity.show(content: View) = setContentView(ScrollView(this).apply {
    clipToPadding = false
    addView(content)
    if (Build.VERSION.SDK_INT >= 30) setOnApplyWindowInsetsListener { v, i ->
        val b = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
        v.setPadding(b.left, b.top, b.right, b.bottom)
        WindowInsets.CONSUMED
    }
})

fun Context.toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

fun Context.describe(p: Problem) = getString(
    when (p) {
        Problem.HOST -> R.string.problem_host
        Problem.PORT -> R.string.problem_port
        Problem.USER -> R.string.problem_user
        Problem.SECRET -> R.string.problem_secret
    }
)
