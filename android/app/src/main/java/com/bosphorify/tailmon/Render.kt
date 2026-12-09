package com.bosphorify.tailmon

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.TypefaceSpan
import android.view.View
import android.widget.RemoteViews
import java.util.Locale

/**
 * Draws the desktop dropdown: header, notice, then a card per live device (bars with their numbers
 * inside, rates line, processes) and a line per offline one. Cards open from the top down while
 * they fit; the rest are one line (desktop CardLayout.plan). A header tap opens or closes a card,
 * "Süreçler" opens or closes the process list, both remembered (Arrangement).
 */
object Render {
    const val ACTION_CARD = "com.bosphorify.tailmon.CARD"
    const val ACTION_PROCS = "com.bosphorify.tailmon.PROCS"
    const val MAX_PROCS = 6                   // desktop HostCard.maxProcs
    private val lastHeight = HashMap<Int, Int>()

    // Heights in dp, matching the layouts.
    const val CHROME = 10 + 24 + 6 + 2        // root padding + title row + gap
    const val NOTICE = 22                     // notice line + gap
    private const val CARD = 24 + 22 + 8      // padding + header + gap below
    private const val ROW = 30                // row_bar: 24 + 6
    private const val GPU_PAIR = 53           // row_gpu: 47 + 6
    private const val RATES = 26
    private const val PROCS_HEAD = 28
    private const val PROC = 22
    private const val LINE = 54               // card_line and card_off: 46 + 8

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

    /** The widget: the desktop dropdown's header, the notice line, the device list. */
    fun build(ctx: Context, heightDp: Int): RemoteViews {
        val root = RemoteViews(ctx.packageName, R.layout.widget_root)
        root.setTextViewText(R.id.summary, summary())
        val notice = notice(ctx)
        if (notice == null) {
            root.setViewVisibility(R.id.notice, View.GONE)
        } else {
            root.setViewVisibility(R.id.notice, View.VISIBLE)
            root.setTextViewText(R.id.notice, notice)
        }
        val room = heightDp - CHROME - (if (notice != null) NOTICE else 0)
        fillList(ctx, root, R.id.machines, room)
        root.setOnClickPendingIntent(R.id.title_row, PendingIntent.getActivity(
            ctx, 3, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        ))
        return root
    }

    /** The device list alone, for the app's screen. */
    fun buildList(ctx: Context, roomDp: Int): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.widget_list)
        fillList(ctx, v, R.id.machines, roomDp)
        return v
    }

    /** "3/3 canlı", plus "· 1 gizli" so a hidden device is not forgotten (desktop header). */
    fun summary(): String {
        val all = Store.states
        if (all.isEmpty()) return ""
        val shown = Arrangement.shown(all)
        var t = "${shown.count { it.status == "live" }}/${shown.size} canlı"
        val hidden = all.size - shown.size
        if (hidden > 0) t += " · $hidden gizli"
        return t
    }

    /** The one fleet-wide notice under the header (desktop fleetNotice), or null. */
    fun notice(ctx: Context): String? {
        val now = System.currentTimeMillis()
        return when {
            !Store.serviceRunning -> "Durduruldu · açmak için Tailmon'a dokun"
            Store.fleetError != null -> "Mini'ye ulaşılamıyor · Tailscale açık mı?"
            Store.lastFetchAt == 0L -> "Bekleniyor…"
            now - Store.lastFetchAt > 30_000 -> "Son ölçüm " + Fmt.age((now - Store.lastFetchAt) / 1000)
            else -> null
        }
    }

    /** Which live devices get a full card for this room (desktop CardLayout.plan). */
    fun plan(ctx: Context, roomDp: Int): Set<String> {
        val shown = ordered(Store.states)
        val items = shown.map { s -> Triple(s.machine.addr, fullHeight(s), Arrangement.pinned(s.machine.addr)) }
        val open = items.filter { it.second != null && it.third == true }.map { it.first }.toMutableSet()
        fun height(o: Set<String>) = items.sumOf { if (it.first in o) it.second!! else LINE }
        for (it in items) {
            if (it.second == null || it.third != null) continue
            val tried = open + it.first
            if (height(tried) > roomDp) break
            open.add(it.first)
        }
        return open
    }

    /** Cards first, then the offline lines, each in the user's order; hidden devices left out. */
    private fun ordered(all: List<MachineState>): List<MachineState> {
        val shown = Arrangement.shown(all)
        return shown.filter { isCard(it) } + shown.filter { !isCard(it) }
    }

    private fun isCard(s: MachineState) = s.status == "live" && s.stats != null

    private fun fullHeight(s: MachineState): Int? {
        val st = s.stats ?: return null
        if (!isCard(s)) return null
        var h = CARD + ROW * 2 + ROW * st.disks.size
        for (g in st.gpus) h += if (memBar(g, st) != null) GPU_PAIR else ROW
        if (s.rates != null) h += RATES
        val procs = minOf(st.procs.size, MAX_PROCS)
        if (procs > 0) {
            h += PROCS_HEAD
            if (Arrangement.isExpanded(s)) h += procs * PROC
        }
        return h
    }

    private fun fillList(ctx: Context, v: RemoteViews, container: Int, roomDp: Int) {
        v.removeAllViews(container)
        val open = plan(ctx, roomDp)
        for (s in ordered(Store.states)) {
            val st = s.stats
            v.addView(container, when {
                isCard(s) && st != null && s.machine.addr in open -> card(ctx, s, st, roomDp)
                isCard(s) && st != null -> line(ctx, s, st, roomDp)
                else -> offline(ctx, s)
            })
        }
    }

    private fun toggle(ctx: Context, action: String, key: String, roomDp: Int): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, 0,
            Intent(ctx, TailmonWidget::class.java).setAction(action)
                .setData(Uri.parse("tailmon://${action.substringAfterLast('.')}/$key?room=$roomDp")),
            PendingIntent.FLAG_IMMUTABLE,
        )

    private fun card(ctx: Context, s: MachineState, st: Stats, roomDp: Int): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.card)
        val key = s.machine.addr
        v.setOnClickPendingIntent(R.id.head, toggle(ctx, ACTION_CARD, key, roomDp))
        v.setOnClickPendingIntent(R.id.procs_head, toggle(ctx, ACTION_PROCS, key, roomDp))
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
        } else if (!Arrangement.isExpanded(s)) {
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
            for (p in st.procs.take(MAX_PROCS)) {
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
    private fun line(ctx: Context, s: MachineState, st: Stats, roomDp: Int): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.card_line)
        v.setOnClickPendingIntent(R.id.line, toggle(ctx, ACTION_CARD, s.machine.addr, roomDp))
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
        v.setTextViewText(R.id.seen, Fmt.presence(s.status))
        return v
    }
}
