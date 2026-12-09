package com.bosphorify.tailmon

import android.app.Activity
import android.graphics.Typeface
import android.util.TypedValue
import android.widget.TextView

/** Small helpers for the app screens, in the desktop's palette and type sizes. */
fun Activity.dp(x: Int) = (x * resources.displayMetrics.density).toInt()

fun Activity.label(text: String, sizeSp: Float, colorRes: Int, bold: Boolean = false) = TextView(this).apply {
    this.text = text
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    setTextColor(getColor(colorRes))
    if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
}

/** The desktop's plain text buttons ("Bitti"): accent colour, semibold. */
fun Activity.textButton(text: String, onClick: () -> Unit) = label(text, 15f, R.color.accent, bold = true).apply {
    setPadding(dp(8), dp(6), dp(8), dp(6))
    setOnClickListener { onClick() }
}

fun Activity.darkBars() {
    window.statusBarColor = getColor(R.color.window)
    window.navigationBarColor = getColor(R.color.window)
}
