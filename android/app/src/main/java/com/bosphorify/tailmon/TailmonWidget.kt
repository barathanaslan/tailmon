package com.bosphorify.tailmon

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.os.Bundle

/** The home-screen widget. It only draws and takes taps; MonitorService does the fetching. */
class TailmonWidget : AppWidgetProvider() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Render.ACTION_CARD, Render.ACTION_PROCS -> {
                Arrangement.load(ctx)
                val uri = intent.data ?: return
                val key = uri.lastPathSegment ?: return
                val room = uri.getQueryParameter("room")?.toIntOrNull() ?: 600
                if (intent.action == Render.ACTION_CARD) Arrangement.toggleCard(ctx, key, room)
                else Arrangement.toggleProcs(ctx, key)
                Render.push(ctx)
                Store.changed()
            }
            else -> super.onReceive(ctx, intent)
        }
    }

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        Arrangement.load(ctx)
        for (id in ids) mgr.updateAppWidget(id, Render.build(ctx, Render.heightOf(mgr, id)))
    }

    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, options: Bundle) {
        Arrangement.load(ctx)
        mgr.updateAppWidget(id, Render.build(ctx, Render.heightOf(mgr, id)))
    }
}
