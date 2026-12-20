package com.phonecontrol.mcp

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Self-updater. Every 30 minutes (and whenever the AI calls update_app) it reads
 * version.json from the latest GitHub release. If there's a newer build it
 * downloads the APK and installs it. On Android 12+ the app can update itself
 * with no prompt; on phones that still show a prompt, the accessibility service
 * taps "Update" automatically (see ControlService.autoConfirm).
 */
object Updater {
    const val REPO = "masjiddude1/phone-control"
    private const val BASE = "https://raw.githubusercontent.com/$REPO/main/updates"

    @Volatile var pendingUntil = 0L      // while > now, auto-confirm installer screens
    @Volatile var status = "Up to date"
    @Volatile private var busy = false

    fun currentVersion(ctx: Context): Long =
        if (Build.VERSION.SDK_INT >= 28) ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode
        else @Suppress("DEPRECATION") ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode.toLong()

    fun startLoop(ctx: Context) {
        val app = ctx.applicationContext
        Thread({
            Thread.sleep(20_000)
            while (ControlService.instance != null) {
                try { checkAndInstall(app) } catch (e: Exception) { status = "Check failed: ${e.message}" }
                Thread.sleep(30 * 60_000L)
            }
        }, "updater").start()
    }

    /** Returns a human-readable result. */
    @Synchronized fun checkAndInstall(ctx: Context): String {
        if (busy) return "An update is already installing."
        val remote = JSONObject(fetch("$BASE/version.json").toString(Charsets.UTF_8))
        val latest = remote.getLong("versionCode")
        val mine = currentVersion(ctx)
        if (latest <= mine) { status = "Up to date (v$mine)"; return status }
        busy = true
        try {
            status = "Downloading v$latest…"
            Prefs.addLog(status)
            val apk = File(ctx.cacheDir, "update.apk")
            apk.writeBytes(fetch("$BASE/${remote.optString("apk", "PhoneControl.apk")}"))
            if (!sameSigner(ctx, apk)) {
                apk.delete()
                status = "Rejected v$latest: not signed with your key"
                Prefs.addLog(status)
                return "Update rejected: the download was not signed with this app's key, so it was deleted and not installed."
            }
            install(ctx, apk)
            status = "Installing v$latest…"
            Prefs.addLog(status)
            return "Downloaded v$latest (you have v$mine). Installing now; the app restarts in a few seconds and the connection will drop briefly."
        } finally {
            busy = false
        }
    }

    /** True only if the downloaded APK is this same app, signed with the same key. */
    private fun sameSigner(ctx: Context, apk: File): Boolean {
        val pm = ctx.packageManager
        if (Build.VERSION.SDK_INT >= 28) {
            val flags = android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
            val theirs = pm.getPackageArchiveInfo(apk.absolutePath, flags) ?: return false
            if (theirs.packageName != ctx.packageName) return false
            val mine = pm.getPackageInfo(ctx.packageName, flags).signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet() ?: return false
            val other = theirs.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet() ?: return false
            return mine.isNotEmpty() && mine == other
        }
        @Suppress("DEPRECATION")
        val theirs = pm.getPackageArchiveInfo(apk.absolutePath, android.content.pm.PackageManager.GET_SIGNATURES) ?: return false
        @Suppress("DEPRECATION")
        val mine = pm.getPackageInfo(ctx.packageName, android.content.pm.PackageManager.GET_SIGNATURES).signatures
        @Suppress("DEPRECATION")
        return theirs.packageName == ctx.packageName && mine?.map { it.toCharsString() }?.toSet() == theirs.signatures?.map { it.toCharsString() }?.toSet()
    }

    private fun fetch(url: String): ByteArray {
        var u = url
        repeat(5) {
            val c = URL(u).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15_000; c.readTimeout = 60_000
            c.setRequestProperty("User-Agent", "PhoneControl")
            when (c.responseCode) {
                in 300..399 -> { u = c.getHeaderField("Location"); c.disconnect() }
                200 -> {
                val host = URL(u).host
                if (URL(u).protocol != "https" || !(host == "github.com" || host.endsWith(".githubusercontent.com")))
                    throw IllegalStateException("Refusing download from $host")
                return c.inputStream.use { it.readBytes() }
            }
                else -> throw IllegalStateException("HTTP ${c.responseCode}")
            }
        }
        throw IllegalStateException("Too many redirects")
    }

    private fun install(ctx: Context, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("base.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            pendingUntil = System.currentTimeMillis() + 3 * 60_000
            val intent = Intent(ctx, InstallReceiver::class.java)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(PendingIntent.getBroadcast(ctx, id, intent, flags).intentSender)
        }
    }
}

/** Receives install progress. If Android insists on a confirmation, show it (and the service taps it). */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(confirm)
            }
            PackageInstaller.STATUS_SUCCESS -> Prefs.addLog("Update installed")
            else -> {
                Updater.pendingUntil = 0
                Updater.status = "Update failed: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}"
                Prefs.addLog(Updater.status)
            }
        }
    }
}
