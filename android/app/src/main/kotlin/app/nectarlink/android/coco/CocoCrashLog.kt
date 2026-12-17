// SPDX-License-Identifier: GPL-3.0-or-later
package app.nectarlink.android.coco

import android.content.Context
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Last crash / non-fatal error, kept in app storage so a failure is
 * diagnosable from the Setup screen without adb. Summary only:
 * timestamp, thread, exception and top stack frames. No transcript,
 * no token, no personal data. */
object CocoCrashLog {
    private const val PREFS = "coco_errors"
    private const val KEY_LAST = "last_error"
    @Volatile private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { record(app, "crash:${thread.name}", error) }
            previous?.uncaughtException(thread, error)
        }
    }

    fun record(context: Context, where: String, error: Throwable) {
        runCatching {
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            val frames = error.stackTrace.take(8)
                .joinToString("\n") { "  at ${it.className}.${it.methodName}:${it.lineNumber}" }
            val text = "$stamp $where ${error.javaClass.simpleName}: " +
                "${error.message?.take(200).orEmpty()}\n$frames"
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_LAST, text.take(2000)).commit()
            Log.e("CocoCrashLog", text)
        }
    }

    fun lastError(context: Context): String =
        runCatching {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_LAST, "") ?: ""
        }.getOrDefault("")
}
