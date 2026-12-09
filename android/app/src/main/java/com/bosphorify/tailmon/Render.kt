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
import android.text.style.TypefaceSpan
import android.view.View
import android.widget.RemoteViews
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Draws the widget the way the desktop dropdown looks: a title row, one card per live machine
 * (bars with their numbers inside, rates line, processes), one line per offline machine.
 * Processes fill whatever height the widget has left; with no room a card shows the
 * collapsed "› Süreçler · python.exe 149%" line, as on the desktop.
 */
object Render {
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
    private val hm = SimpleDateFormat("HH:mm", Locale.ROOT)
    private const val MAX_PROCS = 6
    private val lastHeight = HashMap<Int, Int>()

    // Heights in dp, matching the layouts.
    private const val ROOT = 12 + 30          // root padding + title row
    private const val CARD = 24 + 22 + 8      // padding + header + gap below
    private const val ROW = 30                // row_bar: 24 + 6
    private const val GPU_PAIR = 53           // row_gpu: 47 + 6
    private const val RATES = 26
    private const val PROCS_HEAD = 28
    private const val PROC = 22
    private const val OFF = 54
    private const val LINE = 54              // card_line and card_off: 46 + 8
    private const val SLACK = 6

    /** Re-draws every placed widget from the current Store, each for its own height. */
    fun push(ctx: Context) {
        val mgr = AppWidgetManager.getInstance(ctx)
        for (id in mgr.getAppWidgetIds(ComponentName(ctx, TailmonWidget::class.java))) {
            val h = heightOf(mgr, id)
            if (h != lastHeight[id]) { lastHeight[id] = h; android.util.Log.i("Tailmon", "widget $id height ${h}dp") }
            mgr.updateAppWidget(id, build(ctx, h))
        }
    }

    fun heightOf(mgr: AppWidgetManager, id: Int): Int =
        mgr.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0).takeIf { it > 0 } ?: 600

    fun build(ctx: Context, heightDp: Int): RemoteViews {
        val states = Store.states
        val root = RemoteViews(ctx.packageName, R.layout.widget_root)
        root.removeAllViews(R.id.machines)

        // Fit the height the way the desktop does: when full cards do not fit, the last ones become
        // one line; whatever room is left goes to process rows, one per card per round.
        val live = states.filter { it.online && it.stats != null }
        val full = live.toMutableSet()
        fun used() = ROOT + SLACK + states.sumOf { s -> if (s in full) baseHeight(s, s.stats!!) else LINE }
        for (s in live.reversed()) {
            if (used() <= heightDp) break
            full.remove(s)
        }
        var room = heightDp - used()
        val procs = live.associateWith { 0 }.toMutableMap()
        for (round in 1..MAX_PROCS) {
            for (s in live) {
                if (s in full && s.stats!!.procs.size >= round && room >= PROC) {
                    procs[s] = round; room -= PROC
                }
            }
        }

        for (s in states) {
            val st = s.stats
            root.addView(R.id.machines, when {
                s.online && st != null && s in full -> card(ctx, s, st, procs[s] ?: 0)
                s.online && st != null -> line(ctx, s, st)
                else -> offline(ctx, s)
            })
        }

        val orange = ctx.getColor(R.color.orange)
        val secondary = ctx.getColor(R.color.secondary)
        val (summary, warn) = when {
            !Store.serviceRunning -> "duraklatıldı · uygulamayı aç" to true
            Store.fleetError != null -> "mini yanıt vermiyor · Tailscale açık mı?" to true
            states.isEmpty() -> "bekleniyor" to false
            else -> "${live.size}/${states.size} canlı" to false
        }
        root.setTextViewText(R.id.summary, summary)
        root.setTextColor(R.id.summary, if (warn) orange else secondary)
        root.setTextViewText(R.id.time, if (Store.lastFetchAt > 0) clock.format(Date(Store.lastFetchAt)) else "")
        root.setOnClickPendingIntent(R.id.root, refreshIntent(ctx))
        return root
    }

    private fun baseHeight(s: MachineState, st: Stats): Int {
        var h = CARD + ROW * 2 + ROW * st.disks.size
        for (g in st.gpus) h += if (memBar(g, st) != null) GPU_PAIR else ROW
        if (s.rates != null) h += RATES
        if (st.procs.isNotEmpty()) h += PROCS_HEAD
        return h
    }

    private fun refreshIntent(ctx: Context): PendingIntent = PendingIntent.getForegroundService(
        ctx, 1,
        Intent(ctx, MonitorService::class.java).setAction(MonitorService.ACTION_REFRESH),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun card(ctx: Context, s: MachineState, st: Stats, procCount: Int): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.card)
        v.setTextViewText(R.id.host, s.machine.name)
        v.setTextViewText(R.id.os, Fmt.osName(st.os))
        v.setTextViewText(R.id.uptime, st.uptimeSec?.let { Fmt.uptime(it) } ?: "")

        v.removeAllViews(R.id.rows)
        v.addView(R.id.rows, row(ctx, "CPU", st.cpuPct / 100, R.color.cpu, Fmt.pct(st.cpuPct), null))

        val total = maxOf(st.memTotalMb, 1.0)
        val ramColor = when (st.pressure) {
            "critical" -> R.color.ram_critical
            "warn" -> R.color.ram_warn
            else -> R.color.ram
        }
        val swap = st.swapMb ?: 0.0
        v.addView(R.id.rows, row(
            ctx, "RAM", st.memUsedMb / total, ramColor, Fmt.memPair(st.memUsedMb, st.memTotalMb),
            if (swap >= 100) "swap " + Fmt.mem(swap) else null,
            second = if (swap > 0) (st.memUsedMb + swap) / total else null,
        ))

        for (g in st.gpus) {
            val detail = listOfNotNull(
                g.tempC?.let { String.format(Locale.ROOT, "%.0f°C", it) },
                g.powerW?.let { String.format(Locale.ROOT, "%.0f W", it) },
            ).joinToString(" · ").ifEmpty { null }
            val util = g.util
            val mem = memBar(g, st)
            if (mem == null) {
                v.addView(R.id.rows, row(ctx, "GPU", (util ?: 0.0) / 100, R.color.gpu, util?.let(Fmt::pct) ?: "–", detail))
            } else {
                val r = RemoteViews(ctx.packageName, R.layout.row_gpu)
                r.setTextViewText(R.id.label, "GPU")
                fill(ctx, r, R.id.gbar, R.id.gleft, R.id.gright, (util ?: 0.0) / 100, R.color.gpu, util?.let(Fmt::pct) ?: "–", detail)
                fill(ctx, r, R.id.mbar, R.id.mleft, R.id.mright, mem.first, R.color.vram, mem.second, mem.third)
                v.addView(R.id.rows, r)
            }
        }

        for (d in st.disks.sortedBy { it.mount }) {
            v.addView(R.id.rows, row(
                ctx, Fmt.diskTag(d), if (d.totalGb > 0) d.usedGb / d.totalGb else 0.0, R.color.disk,
                Fmt.diskPair(d.usedGb, d.totalGb), Fmt.diskName(d),
            ))
        }

        val rates = s.rates
        if (rates == null) {
            v.setViewVisibility(R.id.rates, View.GONE)
        } else {
            v.setTextViewText(R.id.rates, ratesLine(ctx, rates))
        }

        v.removeAllViews(R.id.procs)
        if (st.procs.isEmpty()) {
            v.setViewVisibility(R.id.procs_head, View.GONE)
        } else if (procCount == 0) {
            v.setImageViewResource(R.id.chevron, R.drawable.chevron_right)
            val top = st.procs.first()
            val t = SpannableStringBuilder("Süreçler")
            val start = t.length
            t.append(" · ${Fmt.procName(top)} ${Fmt.pct(top.cpuPct)}")
            t.setSpan(ForegroundColorSpan(ctx.getColor(R.color.tertiary)), start, t.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            v.setTextViewText(R.id.procs_title, t)
        } else {
            v.setImageViewResource(R.id.chevron, R.drawable.chevron_down)
            v.setTextViewText(R.id.procs_title, "Süreçler")
            for (p in st.procs.take(procCount)) {
                val r = RemoteViews(ctx.packageName, R.layout.row_proc)
                fill(ctx, r, R.id.bar, R.id.left, R.id.right, minOf(p.cpuPct, 100.0) / 100, R.color.proc,
                    Fmt.procName(p), "${Fmt.pct(p.cpuPct)} · ${Fmt.procMem(p.memMb)}")
                v.addView(R.id.procs, r)
            }
        }
        return v
    }

    /** GPU memory bar: (fraction, left, right), or null when the agent reports none. */
    private fun memBar(g: Gpu, st: Stats): Triple<Double, String, String?>? {
        val used = g.vramUsedMb
        val total = g.vramTotalMb
        if (used != null && total != null && total > 0) {
            return Triple(used / total, Fmt.memPair(used, total), g.fanPct?.let { String.format(Locale.ROOT, "fan %%%.0f", it) })
        }
        val unified = g.unified ?: (total == null)
        if (unified && used != null) {
            return Triple(if (st.memTotalMb > 0) used / st.memTotalMb else 0.0, Fmt.mem(used), "paylaşımlı bellek")
        }
        return null
    }

    private fun row(ctx: Context, label: String, frac: Double, color: Int, left: String, right: String?, second: Double? = null): RemoteViews {
        val r = RemoteViews(ctx.packageName, R.layout.row_bar)
        r.setTextViewText(R.id.label, label)
        fill(ctx, r, R.id.bar, R.id.left, R.id.right, frac, color, left, right, second)
        return r
    }

    private fun fill(
        ctx: Context, v: RemoteViews, bar: Int, leftId: Int, rightId: Int,
        frac: Double, color: Int, left: String, right: String?, second: Double? = null,
    ) {
        val p = (frac.coerceIn(0.0, 1.0) * 1000).toInt()
        val sp = second?.let { (it.coerceIn(0.0, 1.0) * 1000).toInt() } ?: 0
        v.setProgressBar(bar, 1000, p, false)
        v.setInt(bar, "setSecondaryProgress", sp)
        v.setColorStateList(bar, "setProgressTintList", ColorStateList.valueOf(ctx.getColor(color)))
        v.setColorStateList(bar, "setSecondaryProgressTintList", ColorStateList.valueOf(ctx.getColor(R.color.swap)))
        v.setTextViewText(leftId, left)
        v.setTextViewText(rightId, right ?: "")
    }

    /** "ağ ↓ 12.3 KB/s ↑ 14.8 KB/s   disk ↓ 62.1 KB/s ↑ 493 KB/s" — labels dim, values medium. */
    private fun ratesLine(ctx: Context, r: Rates): CharSequence {
        val dim = ctx.getColor(R.color.secondary)
        val b = SpannableStringBuilder()
        fun dimText(t: String) {
            val s = b.length; b.append(t)
            b.setSpan(ForegroundColorSpan(dim), s, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        fun value(x: Double) {
            val s = b.length; b.append(Fmt.rate(x))
            b.setSpan(TypefaceSpan("sans-serif-medium"), s, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        dimText("ağ ↓"); value(r.netRx); dimText(" ↑"); value(r.netTx)
        if (r.diskRead != null && r.diskWrite != null) {
            dimText("  disk ↓"); value(r.diskRead); dimText(" ↑"); value(r.diskWrite)
        }
        return b
    }

    /** "CPU 12%  RAM 99%  GPU 68%" with dim labels (desktop LineCard: whole percents). */
    private fun line(ctx: Context, s: MachineState, st: Stats): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.card_line)
        v.setTextViewText(R.id.host, s.machine.name)
        val dim = ctx.getColor(R.color.secondary)
        val b = SpannableStringBuilder()
        fun metric(label: String, pct: Double) {
            if (b.isNotEmpty()) b.append("   ")
            val a = b.length; b.append(label).append(' ')
            b.setSpan(ForegroundColorSpan(dim), a, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val c = b.length; b.append(String.format(Locale.ROOT, "%.0f%%", pct))
            b.setSpan(TypefaceSpan("sans-serif-medium"), c, b.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        metric("CPU", st.cpuPct)
        metric("RAM", if (st.memTotalMb > 0) 100 * st.memUsedMb / st.memTotalMb else 0.0)
        st.gpus.firstOrNull()?.util?.let { metric("GPU", it) }
        v.setTextViewText(R.id.metrics, b)
        return v
    }

    private fun offline(ctx: Context, s: MachineState): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.card_off)
        v.setTextViewText(R.id.host, s.machine.name)
        v.setTextViewText(R.id.os, Fmt.osName(s.os ?: s.stats?.os))
        v.setTextViewText(R.id.seen, when {
            !s.tried -> "…"
            s.okAt > 0 -> hm.format(Date(s.okAt))
            else -> ""
        })
        return v
    }
}
