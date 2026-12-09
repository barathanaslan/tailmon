package com.bosphorify.tailmon

import android.content.Context
import org.json.JSONObject
import java.time.OffsetDateTime

/** A machine to watch: a display name and its agent's address on the tailnet. */
data class Machine(val name: String, val addr: String)

object Prefs {
    const val DEFAULT_HOSTS = "barathans-mini 100.108.255.119\nbarathans-5090 100.95.91.27\nbarathans-macbook 100.80.159.96"
    const val DEFAULT_INTERVAL = 5

    private fun sp(c: Context) = c.getSharedPreferences("tailmon", Context.MODE_PRIVATE)

    fun hostsText(c: Context): String = sp(c).getString("hosts", DEFAULT_HOSTS) ?: DEFAULT_HOSTS
    fun machines(c: Context): List<Machine> = parseHosts(hostsText(c))
    fun intervalSec(c: Context): Int = sp(c).getInt("interval", DEFAULT_INTERVAL).coerceIn(2, 600)
    fun enabled(c: Context): Boolean = sp(c).getBoolean("enabled", false)

    fun save(c: Context, hosts: String, interval: Int) =
        sp(c).edit().putString("hosts", hosts.trim()).putInt("interval", interval.coerceIn(2, 600)).apply()

    fun setEnabled(c: Context, on: Boolean) = sp(c).edit().putBoolean("enabled", on).apply()

    /** Last OS seen per machine, so an offline card still says "macOS". */
    fun lastOs(c: Context, m: Machine): String? = sp(c).getString("os:${m.addr}", null)
    fun rememberOs(c: Context, m: Machine, os: String?) {
        if (os != null && os != lastOs(c, m)) sp(c).edit().putString("os:${m.addr}", os).apply()
    }

    /** One machine per line: "name address" (address may carry a port; 7020 otherwise). */
    fun parseHosts(text: String): List<Machine> = text.lines().mapNotNull { line ->
        val parts = line.trim().split(Regex("\\s+"))
        if (parts.size < 2 || parts[0].startsWith("#")) return@mapNotNull null
        val addr = if (parts[1].contains(':')) parts[1] else "${parts[1]}:7020"
        Machine(parts[0], addr)
    }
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
    @Volatile var listener: (() -> Unit)? = null

    @Synchronized
    fun sync(machines: List<Machine>) {
        val old = states.associateBy { it.machine }
        states = machines.map { old[it] ?: MachineState(it) }
    }

    fun changed() = listener?.invoke()
}
