package com.bosphorify.tailmon

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.RemoteViews
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

object Render {
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
    private val hm = SimpleDateFormat("HH:mm", Locale.ROOT)

    /** Re-draws every placed widget from the current Store. */
    fun push(ctx: Context) {
        val mgr = AppWidgetManager.getInstance(ctx)
        val ids = mgr.getAppWidgetIds(ComponentName(ctx, TailmonWidget::class.java))
        if (ids.isNotEmpty()) mgr.updateAppWidget(ids, build(ctx))
    }

    fun build(ctx: Context): RemoteViews {
        if (Store.states.isEmpty()) Store.sync(Prefs.machines(ctx))
        val root = RemoteViews(ctx.packageName, R.layout.widget_root)
        root.removeAllViews(R.id.machines)
        val now = System.currentTimeMillis()
        val states = Store.states
        for (s in states) {
            val st = s.stats
            root.addView(R.id.machines, if (s.online && st != null) machine(ctx, s, st) else offline(ctx, s, now))
        }

        val warn = ctx.getColor(R.color.warn)
        val dim = ctx.getColor(R.color.dim)
        val (footer, bad) = when {
            !Store.serviceRunning -> "paused · open Tailmon to start" to true
            states.isNotEmpty() && states.all { it.tried && !it.online } ->
                "no machine answers · is Tailscale on?" to true
            Store.lastFetchAt == 0L -> "waiting for the first update" to false
            else -> "${clock.format(Date(Store.lastFetchAt))} · tap to refresh" to false
        }
        root.setTextViewText(R.id.footer, footer)
        root.setTextColor(R.id.footer, if (bad) warn else dim)
        root.setOnClickPendingIntent(R.id.root, refreshIntent(ctx))
        return root
    }

    private fun refreshIntent(ctx: Context): PendingIntent = PendingIntent.getForegroundService(
        ctx, 1,
        Intent(ctx, MonitorService::class.java).setAction(MonitorService.ACTION_REFRESH),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun machine(ctx: Context, s: MachineState, st: Stats): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.widget_machine)
        val fg = ctx.getColor(R.color.fg)
        val warn = ctx.getColor(R.color.warn)
        v.setTextViewText(R.id.name, s.machine.name)
        v.setTextViewText(R.id.status, st.uptimeSec?.let { "up ${duration(it)}" } ?: "")

        fun bar(row: Int, barId: Int, valId: Int, frac: Double?, text: String, hot: Boolean) {
            v.setViewVisibility(row, View.VISIBLE)
            v.setProgressBar(barId, 1000, ((frac ?: 0.0).coerceIn(0.0, 1.0) * 1000).roundToInt(), false)
            v.setColorStateList(barId, "setProgressTintList", ColorStateList.valueOf(if (hot) warn else fg))
            v.setTextViewText(valId, text)
            v.setTextColor(valId, if (hot) warn else fg)
        }

        val cpu = st.cpuPct
        bar(R.id.cpu_row, R.id.cpu_bar, R.id.cpu_val, cpu?.div(100),
            "${pct(cpu)}${st.cores?.let { "  ${it}c" } ?: ""}", (cpu ?: 0.0) >= 90)

        val memFrac = if (st.memTotalMb != null && st.memUsedMb != null && st.memTotalMb > 0) st.memUsedMb / st.memTotalMb else null
        bar(R.id.ram_row, R.id.ram_bar, R.id.ram_val, memFrac,
            "${gb(st.memUsedMb)}/${gb(st.memTotalMb)}G",
            (memFrac ?: 0.0) >= 0.92 || st.pressure == "critical")

        val g = st.gpus.firstOrNull()
        if (g == null) {
            v.setViewVisibility(R.id.gpu_row, View.GONE)
        } else {
            val parts = listOfNotNull(pct(g.util), g.tempC?.let { "${it.roundToInt()}°" }, g.powerW?.let { "${it.roundToInt()}W" })
            bar(R.id.gpu_row, R.id.gpu_bar, R.id.gpu_val, g.util?.div(100), parts.joinToString(" "), (g.tempC ?: 0.0) >= 85)
        }
        if (g?.vramTotalMb != null && g.vramUsedMb != null && !g.unified && g.vramTotalMb > 0) {
            val f = g.vramUsedMb / g.vramTotalMb
            bar(R.id.vram_row, R.id.vram_bar, R.id.vram_val, f, "${gb(g.vramUsedMb)}/${gb(g.vramTotalMb)}G", f >= 0.97)
        } else {
            v.setViewVisibility(R.id.vram_row, View.GONE)
        }

        // Disks: "C: 570G free · E: 848G free"; low ones in red.
        val disks = SpannableStringBuilder()
        for (d in st.disks.filter { !it.stale && it.totalGb > 0 }) {
            if (disks.isNotEmpty()) disks.append("  ·  ")
            val start = disks.length
            disks.append("${mount(d.mount)} ${num(d.freeGb)}G free")
            if (d.freeGb / d.totalGb < 0.10) {
                disks.setSpan(ForegroundColorSpan(warn), start, disks.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        v.setTextViewText(R.id.disks, disks)

        val extra = buildList {
            if (st.topName != null) add("top ${st.topName.take(18)} ${pct(st.topCpu)}")
            if (s.rxRate != null && s.txRate != null) add("↓${rate(s.rxRate!!)} ↑${rate(s.txRate!!)}")
        }.joinToString("  ·  ")
        v.setTextViewText(R.id.extra, extra)
        return v
    }

    private fun offline(ctx: Context, s: MachineState, now: Long): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.widget_machine_off)
        v.setTextViewText(R.id.name, s.machine.name)
        val text = when {
            !s.tried -> "checking…"
            s.okAt > 0 -> "offline · seen ${if (now - s.okAt < 86_400_000) hm.format(Date(s.okAt)) else duration((now - s.okAt) / 1000) + " ago"}"
            else -> "offline"
        }
        v.setTextViewText(R.id.status, text)
        return v
    }

    private fun pct(x: Double?) = x?.let { "${it.roundToInt()}%" } ?: "–"
    private fun gb(mb: Double?) = mb?.let { num(it / 1024) } ?: "–"
    private fun num(x: Double) = if (x < 100) String.format(Locale.ROOT, "%.1f", x) else x.roundToInt().toString()
    private fun mount(m: String) = m.trimEnd('\\').ifEmpty { m }

    private fun rate(bps: Double): String = when {
        bps >= 1e9 -> String.format(Locale.ROOT, "%.1fG", bps / 1e9)
        bps >= 1e6 -> String.format(Locale.ROOT, "%.1fM", bps / 1e6)
        bps >= 1e3 -> "${(bps / 1e3).roundToInt()}K"
        else -> "${bps.roundToInt()}B"
    }

    fun duration(sec: Long): String {
        val d = sec / 86400; val h = (sec % 86400) / 3600; val m = (sec % 3600) / 60
        return when {
            d > 0 -> "${d}d ${h}h"
            h > 0 -> "${h}h ${m}m"
            else -> "${m}m"
        }
    }
}
