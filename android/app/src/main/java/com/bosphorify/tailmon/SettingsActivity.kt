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
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast

/** ⋯ → Ayarlar: the phone-only settings that have no desktop counterpart. */
class SettingsActivity : Activity() {
    private lateinit var source: EditText
    private lateinit var interval: EditText
    private lateinit var checks: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        darkBars()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(24))
        }
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(label("Ayarlar", 16f, R.color.text, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        head.addView(textButton("Bitti") { finish() })
        col.addView(head, LinearLayout.LayoutParams(MATCH_PARENT, dp(36)))

        fun section(t: String) = col.addView(label(t, 13f, R.color.secondary).apply { setPadding(0, dp(16), 0, dp(6)) })
        fun field(value: String, type: Int) = EditText(this).apply {
            setText(value)
            inputType = type
            typeface = Typeface.MONOSPACE
            textSize = 13f
            setTextColor(getColor(R.color.text))
            setBackgroundResource(R.drawable.card)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        section("Kaynak: mini'nin adresi, sonra adı")
        source = field(Prefs.sourceText(this), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        col.addView(source)
        section("Ana ekran görünürken kaç saniyede bir güncellensin")
        interval = field(Prefs.intervalSec(this).toString(), InputType.TYPE_CLASS_NUMBER)
        col.addView(interval)
        col.addView(textButton("Kaydet") {
            Prefs.save(this, source.text.toString(), interval.text.toString().toIntOrNull() ?: Prefs.DEFAULT_INTERVAL)
            interval.setText(Prefs.intervalSec(this).toString())
            if (Store.serviceRunning) {
                startForegroundService(Intent(this, MonitorService::class.java).setAction(MonitorService.ACTION_REFRESH))
            }
            Toast.makeText(this, "Kaydedildi", Toast.LENGTH_SHORT).show()
        }.apply { gravity = Gravity.END })

        section("İzinler (bir kez)")
        checks = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(checks)

        section("Widget")
        col.addView(textButton("Widget'ı ana ekrana ekle") {
            val mgr = AppWidgetManager.getInstance(this)
            if (mgr.isRequestPinAppWidgetSupported) {
                mgr.requestPinAppWidget(ComponentName(this, TailmonWidget::class.java), null, null)
            }
        })
        col.addView(label("Sonra uzun bas → Yeniden boyutlandır ile sayfaya yay.", 12f, R.color.secondary).apply {
            setPadding(dp(8), 0, 0, 0)
        })
        col.addView(label("Sürüm ${BuildConfig.VERSION_NAME}", 12f, R.color.tertiary).apply { setPadding(0, dp(24), 0, 0) })

        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            setBackgroundColor(getColor(R.color.window))
            addView(android.widget.FrameLayout(this@SettingsActivity).apply { addView(col) })
        })
    }

    override fun onResume() {
        super.onResume()
        drawChecks()
    }

    private fun drawChecks() {
        checks.removeAllViews()
        val notif = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val usage = MonitorService.hasUsageAccess(this)
        val battery = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        row("Bildirim", notif, "Android, widget canlıyken sessiz bir bildirim ister.") {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        row("Kullanım erişimi", usage, "Ana ekranın önde olup olmadığını görür; yalnız o zaman veri çeker.") {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
        row("Pil: kısıtlamasız", battery, "Nothing OS'un servisi arka planda kapatmasını önler.") {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
    }

    private fun row(title: String, ok: Boolean, why: String, fix: () -> Unit) {
        val r = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.card)
            setPadding(dp(12), dp(10), dp(8), dp(10))
        }
        val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        t.addView(label(title, 15f, R.color.text, bold = true))
        t.addView(label(if (ok) "Açık" else why, 12f, if (ok) R.color.secondary else R.color.orange))
        r.addView(t, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        if (!ok) r.addView(textButton("İzin ver") { fix() })
        checks.addView(r, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        drawChecks()
        if (Prefs.enabled(this) && !Store.serviceRunning) MonitorService.start(this)
    }
}
