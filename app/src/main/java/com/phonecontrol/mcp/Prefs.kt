package com.phonecontrol.mcp

import android.content.Context
import java.security.SecureRandom

/** Small wrapper around SharedPreferences plus an in-memory activity log. */
object Prefs {
    private const val FILE = "phone_control"
    private const val KEY_TOKEN = "token"
    private const val KEY_PORT = "port"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_TUNNEL = "tunnel_url"

    const val DEFAULT_PORT = 8765

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun token(ctx: Context): String {
        val existing = sp(ctx).getString(KEY_TOKEN, null)
        if (existing != null) return existing
        val fresh = newToken()
        sp(ctx).edit().putString(KEY_TOKEN, fresh).apply()
        return fresh
    }

    fun regenerateToken(ctx: Context): String {
        val fresh = newToken()
        sp(ctx).edit().putString(KEY_TOKEN, fresh).apply()
        return fresh
    }

    fun port(ctx: Context): Int = sp(ctx).getInt(KEY_PORT, DEFAULT_PORT)

    fun enabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_ENABLED, true)
    fun setEnabled(ctx: Context, on: Boolean) = sp(ctx).edit().putBoolean(KEY_ENABLED, on).apply()

    fun tunnelUrl(ctx: Context): String = sp(ctx).getString(KEY_TUNNEL, "") ?: ""
    fun setTunnelUrl(ctx: Context, url: String) = sp(ctx).edit().putString(KEY_TUNNEL, url).apply()

    fun relayUrl(ctx: Context): String = sp(ctx).getString("relay_url", "") ?: ""
    fun setRelayUrl(ctx: Context, url: String) = sp(ctx).edit().putString("relay_url", url).apply()

    private fun newToken(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        val rnd = SecureRandom()
        return (1..32).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
    }

    // ---- activity log (memory only, newest first) ----
    private val log = ArrayDeque<String>()
    @Synchronized fun addLog(line: String) {
        val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        log.addFirst("$time  $line")
        while (log.size > 60) log.removeLast()
    }
    @Synchronized fun logLines(): List<String> = log.toList()
}
