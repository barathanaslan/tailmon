package com.bosphorify.tailmon

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.os.PowerManager
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView

/**
 * The desktop dropdown, full screen: header (Tailmon · 3/3 canlı · ⋯), the fleet notice and the
 * device list, drawn by the same code as the widget. ⋯ holds the desktop's menu; "Cihazları
 * düzenle…" turns the list into the desktop's edit list.
 */
class MainActivity : Activity() {
    private lateinit var title: LinearLayout
    private lateinit var summary: TextView
    private lateinit var notice: TextView
    private lateinit var scroll: ScrollView
    private lateinit var list: FrameLayout
    private var editing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        darkBars()
        Arrangement.load(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.window))
            setPadding(dp(10), dp(10), dp(10), 0)
        }
        title = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
        }
        col.addView(title, LinearLayout.LayoutParams(MATCH_PARENT, dp(36)))
        summary = label("", 13f, R.color.secondary)
        notice = label("", 12f, R.color.secondary).apply { setPadding(dp(4), dp(2), dp(4), dp(6)) }
        col.addView(notice)
        list = FrameLayout(this)
        scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(list) }
        col.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        setContentView(FrameLayout(this).apply {
            fitsSystemWindows = true   // system bars inset this frame; the column keeps its own padding
            setBackgroundColor(getColor(R.color.window))
            addView(col)
        })
        scroll.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) draw()
        }
    }

    override fun onResume() {
        super.onResume()
        CappedLog.line(this, "app open")
        // Opening Tailmon starts it, as launching the desktop app does; "Tailmon'u durdur" stops it.
        if (!Prefs.enabled(this)) Prefs.setEnabled(this, true)
        // Also when it already runs: that restarts its loop and fetches now.
        if (canRun()) MonitorService.start(this)
        Store.listener = { runOnUiThread { draw() } }
        draw()
    }

    override fun onPause() {
        Store.listener = null
        super.onPause()
    }

    private fun canRun() = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun setupMissing(): Boolean =
        !canRun() || !MonitorService.hasUsageAccess(this) ||
            !getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    private fun draw() {
        drawHeader()
        if (editing) drawEditList() else drawList()
    }

    private fun drawHeader() {
        title.removeAllViews()
        if (editing) {
            title.addView(label("Cihazlar", 16f, R.color.text, bold = true))
            title.addView(label("sırala ve gizle", 13f, R.color.secondary).apply { setPadding(dp(8), 0, 0, 0) },
                LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            title.addView(textButton("Bitti") { editing = false; draw() })
            notice.visibility = View.GONE
            return
        }
        title.addView(label("Tailmon", 16f, R.color.text, bold = true))
        summary.text = Render.summary()
        (summary.parent as? LinearLayout)?.removeView(summary)
        title.addView(summary.apply { setPadding(dp(8), 0, 0, 0) }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        title.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_more)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            setOnClickListener { showMenu(it) }
        }, LinearLayout.LayoutParams(dp(36), dp(36)))

        val text = when {
            setupMissing() -> "Kurulum eksik · Ayarlar'ı aç"
            else -> Render.notice(this)
        }
        notice.visibility = if (text == null) View.GONE else View.VISIBLE
        notice.text = text
        notice.setTextColor(getColor(if (setupMissing()) R.color.orange else R.color.secondary))
        notice.setOnClickListener(if (setupMissing()) View.OnClickListener { openSettings() } else null)
    }

    private fun drawList() {
        val roomDp = (scroll.height / resources.displayMetrics.density).toInt().takeIf { it > 0 }
            ?: ((resources.displayMetrics.heightPixels / resources.displayMetrics.density).toInt() - 120)
        list.removeAllViews()
        list.addView(Render.buildList(this, roomDp).apply(this, list), FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    /** Desktop EditList: every device in the user's order, arrows to move it, an eye to hide it. */
    private fun drawEditList() {
        list.removeAllViews()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val all = Arrangement.sorted(Store.states)
        all.forEachIndexed { i, s ->
            val hidden = Arrangement.isHidden(s)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.card)
                setPadding(dp(6), 0, dp(6), 0)
            }
            fun icon(res: Int, enabled: Boolean, action: () -> Unit) = ImageView(this).apply {
                setImageResource(res)
                alpha = if (enabled) 1f else 0.3f
                isEnabled = enabled
                setPadding(dp(8), dp(8), dp(8), dp(8))
                setOnClickListener { action(); draw() }
            }
            row.addView(icon(R.drawable.ic_up, i > 0) { Arrangement.move(this, s.machine.addr, -1); Render.push(this) }, LinearLayout.LayoutParams(dp(40), dp(40)))
            row.addView(icon(R.drawable.ic_down, i < all.size - 1) { Arrangement.move(this, s.machine.addr, 1); Render.push(this) }, LinearLayout.LayoutParams(dp(40), dp(40)))
            row.addView(label(s.machine.name, 15f, if (hidden) R.color.secondary else R.color.text, bold = true).apply {
                setPadding(dp(4), 0, 0, 0); maxLines = 1
            })
            row.addView(label(Fmt.osName(s.os) + if (hidden) "  · gizli" else "", 13f, R.color.secondary).apply {
                setPadding(dp(7), 0, 0, 0); maxLines = 1
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(icon(if (hidden) R.drawable.ic_eye_off else R.drawable.ic_eye, true) {
                Arrangement.toggleHidden(this, s.machine.addr); Render.push(this)
            }, LinearLayout.LayoutParams(dp(40), dp(40)))
            col.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, dp(52)).apply { bottomMargin = dp(8) })
        }
        list.addView(col)
    }

    /** The desktop ⋯ menu. */
    private fun showMenu(anchor: View) {
        val menu = PopupMenu(ContextThemeWrapper(this, android.R.style.Theme_DeviceDefault), anchor)
        menu.menu.add(0, 1, 1, "Açılışta başlat").apply { isCheckable = true; isChecked = Prefs.bootStart(this@MainActivity) }
        menu.menu.add(0, 2, 2, "Logu göster")
        menu.menu.add(0, 3, 3, "Cihazları düzenle…")
        menu.menu.add(0, 4, 4, "Ayarlar…")
        menu.menu.add(0, 5, 5, "Tailmon'u durdur")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> Prefs.setBootStart(this, !Prefs.bootStart(this))
                2 -> showLog()
                3 -> { editing = true; draw() }
                4 -> openSettings()
                5 -> {
                    Prefs.setEnabled(this, false)
                    startService(Intent(this, MonitorService::class.java).setAction(MonitorService.ACTION_STOP))
                    finish()
                }
            }
            true
        }
        menu.show()
    }

    private fun showLog() {
        val text = TextView(this).apply {
            text = CappedLog.tail(this@MainActivity)
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setTextColor(getColor(R.color.text))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setTextIsSelectable(true)
        }
        val sv = ScrollView(this).apply { addView(text) }
        sv.post { sv.fullScroll(View.FOCUS_DOWN) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Tailmon logu")
            .setView(sv)
            .setPositiveButton("Kapat", null)
            .show()
    }

    /** Back leaves the edit list first, as "Bitti" does. */
    @Deprecated("Back handling for API 31-35")
    override fun onBackPressed() {
        if (editing) { editing = false; draw() } else @Suppress("DEPRECATION") super.onBackPressed()
    }

    private fun openSettings() = startActivity(Intent(this, SettingsActivity::class.java))
}
