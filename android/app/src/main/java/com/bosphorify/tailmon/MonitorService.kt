package com.bosphorify.tailmon

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.util.Log
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Fetches stats only while someone can see them:
 *  - screen off or locked: nothing runs (no timer, no network);
 *  - another app in front: a cheap local check every 1.5 s, no network;
 *  - home screen (or this app) in front: one fetch every N seconds.
 * One request per update: the mini's fleet summary, which covers every machine.
 */
class MonitorService : Service() {
    companion object {
        const val ACTION_REFRESH = "com.bosphorify.tailmon.REFRESH"
        const val ACTION_STOP = "com.bosphorify.tailmon.STOP"
        private const val TAG = "Tailmon"
        private const val CHANNEL = "monitor"
        private const val TICK_MS = 1500L

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, MonitorService::class.java))
        }

        fun hasUsageAccess(ctx: Context): Boolean {
            val ops = ctx.getSystemService(AppOpsManager::class.java)
            return ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName) ==
                AppOpsManager.MODE_ALLOWED
        }
    }

    private val thread = HandlerThread("tailmon-monitor").apply { start() }
    private val handler = Handler(thread.looper)
    private val pool = Executors.newFixedThreadPool(4)

    // All fields below are touched only on `thread`.
    private var screenOn = true
    private var ticking = false
    private var foreground: String? = null
    private var eventsFrom = 0L
    private var nextFetch = 0L
    private var launchers: Set<String> = emptySet()

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            handler.post {
                when (i.action) {
                    Intent.ACTION_SCREEN_OFF -> screenOn = false
                    Intent.ACTION_SCREEN_ON -> { screenOn = true; kick() }
                    Intent.ACTION_USER_PRESENT -> { screenOn = true; nextFetch = 0; findLaunchers(); kick() }
                }
            }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!screenOn || getSystemService(KeyguardManager::class.java).isKeyguardLocked) {
                ticking = false   // USER_PRESENT / SCREEN_ON will restart us
                return
            }
            val now = System.currentTimeMillis()
            if (watching() && now >= nextFetch) {
                fetch(force = false)
                nextFetch = System.currentTimeMillis() + Prefs.intervalSec(this@MonitorService) * 1000L
            }
            handler.postDelayed(this, TICK_MS)
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        goForeground()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT)
        }
        // EXPORTED: USER_PRESENT comes from SystemUI, an app uid, which a NOT_EXPORTED receiver never
        // hears; after a locked screen-on the loop then never restarted. All three actions are
        // protected broadcasts, so no ordinary app can send them.
        registerReceiver(screen, filter, RECEIVER_EXPORTED)
        findLaunchers()
        Store.serviceRunning = true
        Arrangement.load(this)
        CappedLog.line(this, "service start ${BuildConfig.VERSION_NAME}")
        handler.post {
            screenOn = getSystemService(PowerManager::class.java).isInteractive
            eventsFrom = System.currentTimeMillis() - 10 * 60_000
            kick()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        when (intent?.action) {
            ACTION_STOP -> {
                Prefs.setEnabled(this, false)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_REFRESH -> handler.post { fetch(force = true); nextFetch = System.currentTimeMillis() + Prefs.intervalSec(this) * 1000L; kick() }
            else -> handler.post { nextFetch = 0; kick() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        CappedLog.line(this, "service stop")
        unregisterReceiver(screen)
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
        pool.shutdownNow()
        Store.serviceRunning = false
        Render.push(this)
        Store.changed()
        super.onDestroy()
    }

    /** Home-screen apps. Settings also declares a (fallback) home page, so it is left out. */
    private fun findLaunchers() {
        launchers = packageManager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0,
        ).map { it.activityInfo.packageName }.toSet() - setOf("com.android.settings", "android")
        Log.i(TAG, "launchers: $launchers")
    }

    private fun kick() {
        if (!ticking) {
            ticking = true
            handler.post(tick)
        }
    }

    /** Is the home screen (or this app) the app in front? */
    private fun watching(): Boolean {
        if (!hasUsageAccess(this)) return true   // cannot tell: behave as "screen on"
        val now = System.currentTimeMillis()
        val events = getSystemService(UsageStatsManager::class.java).queryEvents(eventsFrom, now)
        val e = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) foreground = e.packageName
            if (e.timeStamp >= eventsFrom) eventsFrom = e.timeStamp + 1
        }
        val fg = foreground ?: return true
        return fg in launchers || fg == packageName
    }

    @Suppress("UNUSED_PARAMETER")
    private fun fetch(force: Boolean) {
        val r = runCatching { Fetcher.fleet(this) }
        val at = System.currentTimeMillis()
        r.fold({ hosts ->
            Store.sync(hosts.map { Machine(it.host, it.ip) })
            for ((s, h) in Store.states.zip(hosts)) {
                s.os = h.os ?: h.stats?.os ?: s.os
                s.local = h.source == "local"
                if (s.status != h.status && s.tried) CappedLog.line(this, "${h.host}: ${s.status} -> ${h.status}")
                s.status = h.status
                if (h.status == "live" && h.stats != null) s.succeed(h.stats, at) else s.offline(at)
            }
            if (Store.fleetError != null) CappedLog.line(this, "fleet ok again")
            Store.fleetError = null
        }, { e ->
            val msg = e.message ?: e.javaClass.simpleName
            if (Store.fleetError != msg) CappedLog.line(this, "fleet fetch failed: $msg")
            Store.fleetError = msg
            Store.states.forEach { it.fail(e, at) }
        })
        Store.lastFetchAt = System.currentTimeMillis()
        Log.d(TAG, "fleet: ${Store.states.count { it.online }}/${Store.states.size} live, error=${Store.fleetError} (fg=$foreground)")
        Render.push(this)
        Store.changed()
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Live widget", NotificationManager.IMPORTANCE_MIN).apply {
                description = "Shown while Tailmon keeps the widget live. Android requires it."
                setShowBadge(false)
            },
        )
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 2, Intent(this, MonitorService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Tailmon")
            .setContentText("Updates only while the home screen is showing")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }
}
