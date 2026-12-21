package com.phonecontrol.mcp

import android.app.Notification
import android.content.Context
import android.view.accessibility.AccessibilityEvent

/** Remembers recent notifications (in memory only) so the AI can read them without opening apps. */
object Notes {
    data class Note(val time: Long, val app: String, val text: String)
    private val list = ArrayDeque<Note>()
    private val codeWords = Regex("code|verif|otp|passcode|pin|2fa|security|login|sign.?in|password", RegexOption.IGNORE_CASE)
    private val digits = Regex("\\b\\d[\\d -]{2,8}\\d\\b")

    fun capture(ctx: Context, e: AccessibilityEvent) {
        val pkg = e.packageName?.toString() ?: return
        if (pkg == ctx.packageName || Guard.isBlocked(ctx, pkg)) return
        val n = e.parcelableData as? Notification
        val title = n?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val body = (n?.extras?.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: n?.extras?.getCharSequence(Notification.EXTRA_TEXT))?.toString()
        var text = listOfNotNull(title, body).joinToString(": ").ifBlank { e.text.joinToString(" ") }.trim()
        if (text.isEmpty()) return
        // Sign-in codes stay private: hide the digits.
        if (codeWords.containsMatchIn(text)) text = digits.replace(text, "[code hidden]")
        val label = try { ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg }
        synchronized(this) {
            list.addFirst(Note(System.currentTimeMillis(), label, text.take(500)))
            while (list.size > 60) list.removeLast()
        }
    }

    @Synchronized fun recent(limit: Int, app: String?): String {
        val fmt = java.text.SimpleDateFormat("MMM d h:mm a", java.util.Locale.US)
        val items = list.filter { app.isNullOrBlank() || it.app.contains(app, true) }.take(limit)
        if (items.isEmpty()) return "No notifications since Phone Control last started."
        return items.joinToString("\n") { "${fmt.format(java.util.Date(it.time))} · ${it.app} · ${it.text}" }
    }
}
