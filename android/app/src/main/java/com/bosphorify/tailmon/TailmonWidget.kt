package com.bosphorify.tailmon

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle

/** The home-screen widget. It only draws; MonitorService does the fetching. */
class TailmonWidget : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        for (id in ids) mgr.updateAppWidget(id, Render.build(ctx, Render.heightOf(mgr, id)))
    }

    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, options: Bundle) {
        mgr.updateAppWidget(id, Render.build(ctx, Render.heightOf(mgr, id)))
    }
}
