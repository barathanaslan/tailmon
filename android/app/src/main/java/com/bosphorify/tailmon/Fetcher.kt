package com.bosphorify.tailmon

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

object Fetcher {
    /** GET http://<addr>/stats from a machine's tailmon agent. Throws on any failure. */
    fun stats(m: Machine): Stats {
        val c = URL("http://${m.addr}/stats").openConnection() as HttpURLConnection
        c.connectTimeout = 1500
        c.readTimeout = 2500
        c.useCaches = false
        val code = c.responseCode
        if (code != 200) {
            c.disconnect()
            throw IOException("HTTP $code")
        }
        // Reading the body to the end and closing the stream (not disconnect()) lets the
        // connection be reused for the next poll.
        val body = c.inputStream.use { it.bufferedReader().readText() }
        return Stats.parse(JSONObject(body))
    }
}
