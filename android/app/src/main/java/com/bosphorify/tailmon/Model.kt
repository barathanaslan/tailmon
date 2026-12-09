package com.bosphorify.tailmon

import android.content.Context
import org.json.JSONObject
import java.time.OffsetDateTime

/** A machine as the fleet summary names it. */
data class Machine(val name: String, val addr: String)

object Prefs {
    /**
     * Where the fleet summary comes from: "address name". The phone's tailnet rules only reach the
     * mini on 8443, where `tailscale serve --http=8443 --set-path /fleet` forwards to the mini's
     * tailmon agent. Serve answers by host name, and the phone has no MagicDNS, so the app
     * connects to the address and sends the name as the Host header.
     */
    const val DEFAULT_SOURCE = "100.108.255.119:8443 barathans-mini.taile11703.ts.net:8443"
    const val DEFAULT_INTERVAL = 5

    private fun sp(c: Context) = c.getSharedPreferences("tailmon", Context.MODE_PRIVATE)

    fun sourceText(c: Context): String = sp(c).getString("source", DEFAULT_SOURCE) ?: DEFAULT_SOURCE
    fun intervalSec(c: Context): Int = sp(c).getInt("interval", DEFAULT_INTERVAL).coerceIn(2, 600)
    fun enabled(c: Context): Boolean = sp(c).getBoolean("enabled", false)

    /** (address, Host header) */
    fun source(c: Context): Pair<String, String> {
        val parts = sourceText(c).trim().split(Regex("\\s+"))
        return parts[0] to (parts.getOrNull(1) ?: parts[0])
    }

    fun save(c: Context, source: String, interval: Int) =
        sp(c).edit().putString("source", source.trim()).putInt("interval", interval.coerceIn(2, 600)).apply()

    fun setEnabled(c: Context, on: Boolean) = sp(c).edit().putBoolean("enabled", on).apply()

    /** "Açılışta başlat" (desktop "Girişte başlat"). */
    fun bootStart(c: Context): Boolean = sp(c).getBoolean("bootStart", true)
    fun setBootStart(c: Context, on: Boolean) = sp(c).edit().putBoolean("bootStart", on).apply()
}

data class Gpu(
    val name: String,
    val util: Double?,
    val vramUsedMb: Double?,
    val vramTotalMb: Double?,
    val tempC: Double?,
    val powerW: Double?,
    val fanPct: Double?,
    val unified: Boolean?,
)

data class Disk(
    val mount: String,
    val label: String?,
    val freeGb: Double,
    val totalGb: Double,
    val usedGb: Double,
)

data class Proc(val name: String, val cpuPct: Double, val memMb: Double, val command: String?)

/** The parts of an agent's /stats reply that the widget shows. */
data class Stats(
    val host: String,
    val os: String?,
    val sampledAtMs: Long,
    val uptimeSec: Long?,
    val cpuPct: Double,
    val memTotalMb: Double,
    val memUsedMb: Double,
    val swapMb: Double?,
    val pressure: String?,
    val gpus: List<Gpu>,
    val disks: List<Disk>,
    val rxBytes: Long?,
    val txBytes: Long?,
    val readBytes: Long?,
    val writeBytes: Long?,
    val procs: List<Proc>,
) {
    companion object {
        private fun JSONObject.num(k: String): Double? =
            if (!has(k) || isNull(k)) null else optDouble(k).takeIf { !it.isNaN() }

        private fun JSONObject.str(k: String): String? =
            if (!has(k) || isNull(k)) null else optString(k)

        private fun JSONObject.bool(k: String): Boolean? =
            if (!has(k) || isNull(k)) null else optBoolean(k)

        fun parse(j: JSONObject): Stats {
            val cpu = j.optJSONObject("cpu") ?: JSONObject()
            val mem = j.optJSONObject("mem") ?: JSONObject()
            val net = j.optJSONObject("net") ?: JSONObject()
            val io = j.optJSONObject("disk_io") ?: JSONObject()
            val gpus = j.optJSONArray("gpu")?.let { a ->
                (0 until a.length()).map { i ->
                    val g = a.getJSONObject(i)
                    Gpu(
                        g.optString("name"), g.num("util_pct"), g.num("vram_used_mb"),
                        g.num("vram_total_mb"), g.num("temp_c"), g.num("power_w"),
                        g.num("fan_pct"), g.bool("unified"),
                    )
                }
            } ?: emptyList()
            val disks = j.optJSONArray("disks")?.let { a ->
                (0 until a.length()).map { i ->
                    val d = a.getJSONObject(i)
                    val total = d.num("total_gb") ?: 0.0
                    val free = d.num("free_gb") ?: 0.0
                    Disk(d.optString("mount"), d.str("label"), free, total, d.num("used_gb") ?: (total - free))
                }
            } ?: emptyList()
            val procs = j.optJSONArray("top_procs")?.let { a ->
                (0 until a.length()).map { i ->
                    val p = a.getJSONObject(i)
                    Proc(p.optString("name"), p.num("cpu_pct") ?: 0.0, p.num("mem_mb") ?: 0.0, p.str("command"))
                }
            } ?: emptyList()
            val sampled = j.str("sampled_at")?.let {
                runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull()
            } ?: System.currentTimeMillis()
            return Stats(
                host = j.optString("host"),
                os = j.str("os"),
                sampledAtMs = sampled,
                uptimeSec = j.num("uptime_sec")?.toLong(),
                cpuPct = cpu.num("percent") ?: 0.0,
                memTotalMb = mem.num("total_mb") ?: 0.0,
                memUsedMb = mem.num("used_mb") ?: 0.0,
                swapMb = mem.num("swap_used_mb"),
                pressure = mem.str("pressure"),
                gpus = gpus,
                disks = disks,
                rxBytes = net.num("rx_bytes")?.toLong(),
                txBytes = net.num("tx_bytes")?.toLong(),
                readBytes = io.num("read_bytes")?.toLong(),
                writeBytes = io.num("write_bytes")?.toLong(),
                procs = procs,
            )
        }
    }
}

/** Bytes per second between two samples (desktop Rates). */
data class Rates(val netRx: Double, val netTx: Double, val diskRead: Double?, val diskWrite: Double?)

/** What the phone currently knows about one machine. */
class MachineState(val machine: Machine) {
    var os: String? = null
    var status = "pending"    // live, offline, no-agent, unreachable, pending (the fleet report's)
    var local = false         // the machine that serves the report
    var stats: Stats? = null
    var online = false
    var tried = false
    var okAt = 0L
    var failAt = 0L
    var error: String? = null
    var rates: Rates? = null

    fun succeed(s: Stats, now: Long) {
        val prev = stats
        if (prev != null && s.sampledAtMs == prev.sampledAtMs) {
            // The agent served its cached sample again: keep the last rates.
        } else if (prev != null && online) {
            val dt = (s.sampledAtMs - prev.sampledAtMs) / 1000.0
            fun r(a: Long?, b: Long?) = if (a != null && b != null && dt > 0.5 && a >= b) (a - b) / dt else null
            val rx = r(s.rxBytes, prev.rxBytes)
            val tx = r(s.txBytes, prev.txBytes)
            rates = if (rx != null && tx != null) Rates(rx, tx, r(s.readBytes, prev.readBytes), r(s.writeBytes, prev.writeBytes)) else null
        } else {
            rates = null
        }
        stats = s; online = true; tried = true; okAt = now; error = null
    }

    /** The fleet lists the machine but its agent did not answer the mini. */
    fun offline(now: Long) {
        online = false; tried = true; failAt = now; error = null; rates = null
    }

    fun fail(e: Throwable, now: Long) {
        online = false; tried = true; failAt = now
        error = e.message ?: e.javaClass.simpleName
        rates = null
    }
}

/** Process-wide state shared by the service, the widget and the app screen. */
object Store {
    @Volatile var states: List<MachineState> = emptyList()
    @Volatile var lastFetchAt = 0L
    @Volatile var serviceRunning = false
    @Volatile var fleetError: String? = null
    @Volatile var listener: (() -> Unit)? = null

    @Synchronized
    fun sync(machines: List<Machine>) {
        val old = states.associateBy { it.machine }
        states = machines.map { old[it] ?: MachineState(it) }
    }

    fun changed() = listener?.invoke()
}
