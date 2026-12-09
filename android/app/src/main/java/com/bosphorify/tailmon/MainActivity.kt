package com.bosphorify.tailmon

import android.Manifest
import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Settings, the three one-time permissions, start/stop, and a live preview of the widget. */
class MainActivity : Activity() {
    private lateinit var hosts: EditText
    private lateinit var interval: EditText
    private lateinit var checks: LinearLayout
    private lateinit var toggle: Button
    private lateinit var preview: FrameLayout

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }
        fun text(s: String, size: Float = 14f, color: Int = 0xFFBBBBBB.toInt(), top: Int = 0) = TextView(this).apply {
            text = s; setTextSize(TypedValue.COMPLEX_UNIT_SP, size); setTextColor(color)
            setPadding(0, dp(top), 0, dp(4))
        }.also { col.addView(it) }

        text("Tailmon", 28f, 0xFFFFFFFF.toInt()).typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        text("Reads each machine's stats over Tailscale. Nothing on this phone listens for connections.")

        text("Machines: name and Tailscale IP, one per line", top = 18)
        hosts = EditText(this).apply {
            setText(Prefs.hostsText(this@MainActivity))
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setTextColor(0xFFFFFFFF.toInt())
        }
        col.addView(hosts)

        text("Update every N seconds while the home screen is showing", top = 12)
        interval = EditText(this).apply {
            setText(Prefs.intervalSec(this@MainActivity).toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(0xFFFFFFFF.toInt())
        }
        col.addView(interval)
        col.addView(Button(this).apply {
            text = "Save"
            setOnClickListener {
                Prefs.save(this@MainActivity, hosts.text.toString(), interval.text.toString().toIntOrNull() ?: Prefs.DEFAULT_INTERVAL)
                interval.setText(Prefs.intervalSec(this@MainActivity).toString())
                Store.sync(Prefs.machines(this@MainActivity))
                refreshNow()
            }
        })

        text("One-time setup", 16f, 0xFFFFFFFF.toInt(), top = 18)
        checks = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(checks)

        toggle = Button(this)
        col.addView(toggle)
        col.addView(Button(this).apply {
            text = "Add widget to home screen"
            setOnClickListener {
                val mgr = AppWidgetManager.getInstance(this@MainActivity)
                if (mgr.isRequestPinAppWidgetSupported) {
                    mgr.requestPinAppWidget(ComponentName(this@MainActivity, TailmonWidget::class.java), null, null)
                } else {
                    Toast.makeText(this@MainActivity, "Long-press the home screen, open Widgets, find Tailmon.", Toast.LENGTH_LONG).show()
                }
            }
        })

        text("Widget preview", 16f, 0xFFFFFFFF.toInt(), top = 18)
        text("Add the widget from the home screen's widget list, then stretch it over a whole page.")
        preview = FrameLayout(this)
        col.addView(preview, LinearLayout.LayoutParams(MATCH_PARENT, dp(620)))

        setContentView(ScrollView(this).apply { setBackgroundColor(0xFF000000.toInt()); addView(col) })
    }

    override fun onResume() {
        super.onResume()
        Store.listener = { runOnUiThread { drawPreview() } }
        if (Prefs.enabled(this) && !Store.serviceRunning) MonitorService.start(this)
        drawChecks()
        drawPreview()
    }

    override fun onPause() {
        Store.listener = null
        super.onPause()
    }

    private fun refreshNow() {
        if (Store.serviceRunning) {
            startForegroundService(Intent(this, MonitorService::class.java).setAction(MonitorService.ACTION_REFRESH))
        }
        drawPreview()
    }

    private fun drawChecks() {
        checks.removeAllViews()
        val notif = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val usage = MonitorService.hasUsageAccess(this)
        val battery = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        row("Notifications", notif, "Android shows one silent notification while the widget is live.") {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        row("Usage access", usage, "Lets the app see whether the home screen is in front, so it fetches only then. Find Tailmon in the list and allow it.") {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
        row("Battery: unrestricted", battery, "Stops Nothing OS from killing the service in the background.") {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
        val on = Prefs.enabled(this)
        toggle.text = if (on) "Stop live widget" else "Start live widget"
        toggle.setOnClickListener {
            if (on) {
                Prefs.setEnabled(this, false)
                startService(Intent(this, MonitorService::class.java).setAction(MonitorService.ACTION_STOP))
            } else {
                Prefs.setEnabled(this, true)
                MonitorService.start(this)
            }
            toggle.postDelayed({ drawChecks(); drawPreview() }, 300)
        }
    }

    private fun row(title: String, ok: Boolean, why: String, fix: () -> Unit) {
        val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        t.addView(TextView(this).apply {
            text = (if (ok) "✓  " else "✗  ") + title
            setTextColor(if (ok) 0xFFFFFFFF.toInt() else 0xFFD71921.toInt()); textSize = 15f
        })
        if (!ok) t.addView(TextView(this).apply { text = why; setTextColor(0xFF8A8A8A.toInt()); textSize = 12f })
        r.addView(t, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (!ok) r.addView(Button(this).apply { text = "Allow"; setOnClickListener { fix() } })
        r.setPadding(0, dp(6), 0, dp(6))
        checks.addView(r)
    }

    private fun drawPreview() {
        preview.removeAllViews()
        val v: View = Render.build(this, 620).apply(this, preview)
        preview.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        drawChecks()
    }
}
