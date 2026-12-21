package com.phonecontrol.mcp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Asks the phone's owner with a notification that has buttons, then waits for the tap.
 * Only a tap on this phone counts as an answer; the AI can't answer for you
 * (it's refused while this app or the notification shade is on screen).
 */
object Approvals {
    private const val CHANNEL = "approvals"
    private val nextId = AtomicInteger(100)
    private val answers = ConcurrentHashMap<Int, String>()
    private val latches = ConcurrentHashMap<Int, CountDownLatch>()
    @Volatile var waiting = 0   // >0 while a question is open

    /** Shows a notification with the given buttons and blocks until one is tapped or it times out. */
    fun ask(ctx: Context, title: String, body: String, buttons: List<Pair<String, String>>, timeoutSec: Long,
            autoDone: (() -> Boolean)? = null): String? {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Requests from the AI", NotificationManager.IMPORTANCE_HIGH))
        val id = nextId.getAndIncrement()
        val latch = CountDownLatch(1)
        latches[id] = latch
        val b = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentText(body)
            .setAutoCancel(true)
        buttons.forEachIndexed { i, (label, value) ->
            val intent = Intent(ctx, ApprovalReceiver::class.java).putExtra("id", id).putExtra("answer", value)
            val pi = PendingIntent.getBroadcast(ctx, id * 10 + i, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            b.addAction(Notification.Action.Builder(null, label, pi).build())
        }
        try { nm.notify(id, b.build()) } catch (_: SecurityException) { return null }
        waiting++
        try {
            if (autoDone == null) latch.await(timeoutSec, TimeUnit.SECONDS)
            else {
                val end = System.currentTimeMillis() + timeoutSec * 1000
                var streak = 0
                while (System.currentTimeMillis() < end && !latch.await(1, TimeUnit.SECONDS)) {
                    streak = if (try { autoDone() } catch (_: Exception) { false }) streak + 1 else 0
                    if (streak >= 3) { answers[id] = "done"; break }
                }
            }
        } finally {
            waiting--
            latches.remove(id)
            nm.cancel(id)
        }
        return answers.remove(id)
    }

    fun answer(id: Int, value: String) {
        answers[id] = value
        latches[id]?.countDown()
    }
}

class ApprovalReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Approvals.answer(intent.getIntExtra("id", -1), intent.getStringExtra("answer") ?: return)
    }
}
