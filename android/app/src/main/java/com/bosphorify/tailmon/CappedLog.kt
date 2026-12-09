package com.bosphorify.tailmon

import android.content.Context
import java.io.File
import java.time.Instant

/** Append-only log, emptied when it passes 1 MB (desktop CappedLog). "Logu göster" opens it. */
object CappedLog {
    private fun file(ctx: Context) = File(ctx.filesDir, "tailmon.log")

    @Synchronized
    fun line(ctx: Context, msg: String) {
        val f = file(ctx)
        if (f.length() > 1_000_000) f.delete()
        f.appendText("${Instant.now()} $msg\n")
    }

    fun tail(ctx: Context, lines: Int = 300): String {
        val f = file(ctx)
        if (!f.exists()) return "(boş)"
        return f.readLines().takeLast(lines).joinToString("\n")
    }
}
