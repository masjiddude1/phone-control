package com.phonecontrol.mcp

import android.content.Context
import java.io.File

/**
 * Runs the bundled cloudflared binary to make a free "quick tunnel":
 * a public https://xxxx.trycloudflare.com address that forwards to the
 * local MCP server. No account and no Termux needed.
 */
object Tunnel {
    @Volatile var url: String = ""
        private set
    @Volatile var status: String = "Not started"
        private set
    @Volatile private var process: Process? = null
    @Volatile private var wanted = false
    var onChange: (() -> Unit)? = null

    private val urlRegex = Regex("https://[a-z0-9-]+\\.trycloudflare\\.com")

    @Synchronized fun start(ctx: Context) {
        if (process != null) return
        wanted = true
        val app = ctx.applicationContext
        val bin = File(app.applicationInfo.nativeLibraryDir, "libcloudflared.so")
        if (!bin.exists()) { set("This phone isn't supported (needs a 64-bit ARM phone).", ""); return }
        val home = File(app.filesDir, "cf").apply { mkdirs() }
        Thread({ runLoop(app, bin, home) }, "tunnel").start()
    }

    @Synchronized fun stop() {
        wanted = false
        process?.destroy()
        process = null
        set("Stopped", "")
    }

    fun restart(ctx: Context) { stop(); Thread.sleep(300); start(ctx) }

    private fun runLoop(ctx: Context, bin: File, home: File) {
        var attempt = 0
        while (wanted) {
            attempt++
            set("Connecting…", "")
            try {
                val pb = ProcessBuilder(
                    bin.absolutePath, "tunnel", "--no-autoupdate",
                    "--protocol", "http2",
                    "--url", "http://127.0.0.1:${Prefs.port(ctx)}"
                ).redirectErrorStream(true)
                pb.environment()["HOME"] = home.absolutePath
                pb.environment()["TMPDIR"] = ctx.cacheDir.absolutePath
                val p = pb.start()
                synchronized(this) { process = p }
                p.inputStream.bufferedReader().forEachLine { line ->
                    urlRegex.find(line)?.let { m ->
                        if (m.value != url && !m.value.startsWith("https://api.")) {
                            set("Online", m.value)
                            Prefs.addLog("Tunnel online")
                        }
                    }
                    if (line.contains("Registered tunnel connection")) set("Online", url)
                }
                p.waitFor()
            } catch (e: Exception) {
                Prefs.addLog("Tunnel error: ${e.message}")
            }
            synchronized(this) { process = null }
            if (!wanted) break
            set("Reconnecting…", "")
            Thread.sleep((attempt * 3000L).coerceAtMost(30_000))
        }
    }

    private fun set(s: String, u: String) {
        status = s; url = u
        onChange?.invoke()
    }
}
