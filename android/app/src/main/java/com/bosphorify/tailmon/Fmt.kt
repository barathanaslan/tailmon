package com.bosphorify.tailmon

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/** The desktop app's Turkish strings and number formats (menubar/Sources/Tailmon/Format.swift). */
object Fmt {
    private fun f(fmt: String, vararg a: Any) = String.format(Locale.ROOT, fmt, *a)

    /** "14%" from 10 up, "9.6%" / "0.2%" below. */
    fun pct(v: Double): String = when {
        v <= 0 -> "0%"
        v >= 9.95 -> f("%.0f%%", v)
        else -> f("%.1f%%", v)
    }

    /** "18.9 / 32 G" */
    fun memPair(usedMb: Double, totalMb: Double) = f("%.1f / %s G", usedMb / 1024, trimmed(totalMb / 1024))

    /** "3.1 G" */
    fun mem(mb: Double) = f("%.1f G", mb / 1024)

    /** "372 / 494 G", "1.2 / 1.8 T", "3.2 / 7.5 G". */
    fun diskPair(used: Double, total: Double): String = when {
        total >= 1000 -> f("%.1f / %.1f T", used / 1024, total / 1024)
        total < 9.95 -> f("%.1f / %.1f G", used, total)
        else -> f("%.0f / %.0f G", used, total)
    }

    /** "149 M", "11.2 G". */
    fun procMem(mb: Double) = if (mb >= 1024) f("%.1f G", mb / 1024) else f("%.0f M", mb)

    /** "6.00 KB/s", "88.8 KB/s", "880 KB/s", "1.20 MB/s"; "0 KB/s" when idle. */
    fun rate(bps: Double): String {
        var v = maxOf(0.0, bps) / 1024
        if (v < 0.005) return "0 KB/s"
        for (unit in listOf("KB/s", "MB/s", "GB/s")) {
            if (v < 999.5 || unit == "GB/s") return sig3(v) + " " + unit
            v /= 1024
        }
        return ""
    }

    private fun sig3(v: Double) = when {
        v < 9.995 -> f("%.2f", v)
        v < 99.95 -> f("%.1f", v)
        else -> f("%.0f", v)
    }

    /** "23g 20s", "9s 12dk", "41dk". */
    fun uptime(sec: Long): String {
        val d = sec / 86_400; val h = (sec % 86_400) / 3_600; val m = (sec % 3_600) / 60
        return when {
            d > 0 -> "${d}g ${h}s"
            h > 0 -> "${h}s ${m}dk"
            else -> "${m}dk"
        }
    }

    /** "2 sn önce", "3 dk önce". */
    fun age(sec: Long): String = if (sec < 60) "$sec sn önce" else "${sec / 60} dk önce"

    /** Desktop DevicePresence.label */
    fun presence(status: String): String = when (status) {
        "live" -> "Ölçüm bekleniyor"
        "offline" -> "Çevrimdışı"
        "no-agent" -> "Ajan yanıt vermiyor"
        "unreachable" -> "Ulaşılamıyor"
        else -> "Durum bilinmiyor"
    }

    fun driveLetter(d: Disk): String? {
        val m = d.mount
        return if (m.length >= 2 && m[1] == ':' && m[0].isLetter()) m[0].uppercase() else null
    }

    /** Label column: the drive letter on Windows ("C"), "Disk" elsewhere. */
    fun diskTag(d: Disk) = driveLetter(d) ?: "Disk"

    /** Dimmed name on the bar's right, only for extra (non-root) macOS/Linux volumes. */
    fun diskName(d: Disk): String? {
        if (driveLetter(d) != null || d.mount == "/") return null
        if (!d.label.isNullOrEmpty()) return d.label
        return d.mount.trimEnd('/').substringAfterLast('/')
    }

    /** A process named only by a version ("2.1.318", the claude CLI) is shown by its tool's directory. */
    fun procName(p: Proc): String {
        val cmd = p.command ?: return p.name
        if (!isVersion(p.name)) return p.name
        val i = cmd.indexOf("/" + p.name)
        if (i < 0) return p.name
        val skip = setOf("versions", "version", "bin", "current", "releases", "libexec")
        for (c in cmd.substring(0, i).split('/').filter { it.isNotEmpty() }.reversed()) {
            if (c.lowercase() !in skip && !isVersion(c) && !c.startsWith(".")) return c
        }
        return p.name
    }

    private fun isVersion(s: String): Boolean {
        val parts = s.split('.')
        return parts.size >= 2 && parts.all { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    fun osName(os: String?): String = when (os?.lowercase()) {
        "macos", "darwin" -> "macOS"
        "windows" -> "Windows"
        "linux" -> "Linux"
        null -> ""
        else -> os
    }

    /** 31.84 -> "32" (within 2% of a whole number), 15.5 -> "15.5", 128.3 -> "128". */
    fun trimmed(v: Double): String {
        val r = v.roundToLong().toDouble()
        return if (v >= 100 || (r > 0 && abs(v - r) / r < 0.02)) f("%.0f", r) else f("%.1f", v)
    }
}
