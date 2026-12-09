package com.bosphorify.tailmon

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** One machine in the mini agent's /fleet report. */
data class FleetHost(val host: String, val ip: String, val os: String?, val status: String, val source: String, val stats: Stats?)

object Fetcher {
    /** GET /fleet?top=6 from the mini (see Prefs.DEFAULT_SOURCE). Throws on any failure. */
    fun fleet(ctx: Context): List<FleetHost> {
        val (addr, hostHeader) = Prefs.source(ctx)
        val c = URL("http://$addr/fleet?top=6").openConnection() as HttpURLConnection
        c.setRequestProperty("Host", hostHeader)
        c.connectTimeout = 2000
        c.readTimeout = 6000   // the mini waits up to ~2.5 s for a machine that is off
        c.useCaches = false
        val code = c.responseCode
        if (code != 200) {
            c.disconnect()
            throw IOException("HTTP $code")
        }
        // Reading the body to the end and closing the stream (not disconnect()) lets the
        // connection be reused for the next poll.
        val body = c.inputStream.use { it.bufferedReader().readText() }
        val hosts = JSONObject(body).getJSONArray("hosts")
        return (0 until hosts.length()).map { i ->
            val h = hosts.getJSONObject(i)
            FleetHost(
                host = h.optString("host"),
                ip = h.optString("ip"),
                os = h.optString("os").ifEmpty { null },
                status = h.optString("status"),
                source = h.optString("source"),
                stats = h.optJSONObject("stats")?.let { Stats.parse(it) },
            )
        }
    }
}
