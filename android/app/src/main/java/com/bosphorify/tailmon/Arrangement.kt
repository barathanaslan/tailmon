package com.bosphorify.tailmon

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * What the user arranged, as on the desktop (Arrangement.swift): device order, hidden devices,
 * cards pinned open or closed, process lists open or closed. Keyed by tailnet IP.
 */
object Arrangement {
    private const val KEY = "arrangement.v1"

    private var order = mutableListOf<String>()
    private var hidden = mutableSetOf<String>()
    private var pinned = mutableMapOf<String, Boolean>()
    private var procs = mutableMapOf<String, Boolean>()
    private var loaded = false

    @Synchronized
    fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        val raw = ctx.getSharedPreferences("tailmon", Context.MODE_PRIVATE).getString(KEY, null) ?: return
        runCatching {
            val j = JSONObject(raw)
            order = j.optJSONArray("order")?.let { a -> (0 until a.length()).map { a.getString(it) } }?.toMutableList() ?: order
            hidden = j.optJSONArray("hidden")?.let { a -> (0 until a.length()).map { a.getString(it) } }?.toMutableSet() ?: hidden
            pinned = j.optJSONObject("pinned")?.let { o -> o.keys().asSequence().associateWith { o.getBoolean(it) } }?.toMutableMap() ?: pinned
            procs = j.optJSONObject("procs")?.let { o -> o.keys().asSequence().associateWith { o.getBoolean(it) } }?.toMutableMap() ?: procs
        }
    }

    private fun save(ctx: Context) {
        val j = JSONObject()
            .put("order", JSONArray(order))
            .put("hidden", JSONArray(hidden.toList()))
            .put("pinned", JSONObject(pinned as Map<*, *>))
            .put("procs", JSONObject(procs as Map<*, *>))
        ctx.getSharedPreferences("tailmon", Context.MODE_PRIVATE).edit().putString(KEY, j.toString()).apply()
    }

    /** Every device in the user's order; devices never placed keep the report's order, after the placed ones. */
    fun sorted(all: List<MachineState>): List<MachineState> {
        val rank = order.withIndex().associate { it.value to it.index }
        return all.withIndex().sortedWith(compareBy({ rank[it.value.machine.addr] ?: Int.MAX_VALUE }, { it.index })).map { it.value }
    }

    fun shown(all: List<MachineState>) = sorted(all).filter { it.machine.addr !in hidden }

    fun isHidden(s: MachineState) = s.machine.addr in hidden

    fun pinned(key: String): Boolean? = pinned[key]

    /** Desktop default: the process list is open on the machine that serves the report, closed elsewhere. */
    fun isExpanded(s: MachineState) = procs[s.machine.addr] ?: s.local

    @Synchronized
    fun toggleProcs(ctx: Context, key: String) {
        val s = Store.states.firstOrNull { it.machine.addr == key } ?: return
        procs[key] = !isExpanded(s)
        save(ctx)
    }

    /**
     * A tap on a card's header: open becomes one line and back. It keeps the weakest pin that gets
     * there, so a card closed and opened again is automatic again (desktop FleetModel.toggleCard).
     */
    @Synchronized
    fun toggleCard(ctx: Context, key: String, roomDp: Int) {
        val wasOpen = key in Render.plan(ctx, roomDp)
        pinned.remove(key)
        if ((key in Render.plan(ctx, roomDp)) == wasOpen) pinned[key] = !wasOpen
        save(ctx)
    }

    @Synchronized
    fun move(ctx: Context, key: String, step: Int) {
        val keys = sorted(Store.states).map { it.machine.addr }.toMutableList()
        val i = keys.indexOf(key)
        val j = i + step
        if (i < 0 || j !in keys.indices) return
        keys[i] = keys[j].also { keys[j] = keys[i] }
        order = keys
        save(ctx)
    }

    @Synchronized
    fun toggleHidden(ctx: Context, key: String) {
        if (!hidden.remove(key)) hidden.add(key)
        save(ctx)
    }
}
