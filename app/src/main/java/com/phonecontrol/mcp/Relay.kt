package com.phonecontrol.mcp

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Connects out to the Vercel relay and waits for requests (long polling).
 * The phone opens the connection, so nothing on the phone is exposed to the internet,
 * and the address (https://<relay>/mcp/<key>) never changes.
 */
object Relay {
    const val DEFAULT_URL = "https://phone-control-relay.vercel.app"

    @Volatile var status = "Not started"
        private set
    @Volatile private var running = false
    private val pool = Executors.newFixedThreadPool(3)
    var onChange: (() -> Unit)? = null

    fun base(ctx: Context): String = Prefs.relayUrl(ctx).ifEmpty { DEFAULT_URL }.trimEnd('/')
    fun configured(ctx: Context) = base(ctx).startsWith("https://")

    fun start(svc: ControlService, mcp: McpHandler) {
        if (running || !configured(svc)) return
        running = true
        Thread({ loop(svc, mcp) }, "relay").start()
    }

    fun stop() { running = false; set("Stopped") }

    private fun loop(svc: ControlService, mcp: McpHandler) {
        var fails = 0
        while (running && ControlService.instance != null) {
            try {
                val token = Prefs.token(svc)
                val c = URL("${base(svc)}/api/poll").openConnection() as HttpURLConnection
                c.connectTimeout = 15_000; c.readTimeout = 40_000
                c.setRequestProperty("Authorization", "Bearer $token")
                c.setRequestProperty("User-Agent", "PhoneControl")
                val code = c.responseCode
                if (code == 204) { fails = 0; set("Online"); c.disconnect(); continue }
                if (code != 200) throw IllegalStateException("HTTP $code")
                val item = JSONObject(c.inputStream.bufferedReader().readText())
                c.disconnect()
                fails = 0; set("Online")
                pool.execute { answer(svc, mcp, token, item) }
            } catch (e: Exception) {
                fails++
                set("Reconnecting… (${e.message})")
                Thread.sleep((fails * 2000L).coerceAtMost(30_000))
            }
        }
        running = false
    }

    private fun answer(svc: ControlService, mcp: McpHandler, token: String, item: JSONObject) {
        val req = HttpServer.Request("POST", "/mcp/$token", mapOf("content-type" to "application/json"),
            item.getString("body").toByteArray())
        val resp = mcp.handle(req)
        val out = JSONObject().put("id", item.getString("id")).put("status", resp.status)
            .put("contentType", resp.contentType).put("body", String(resp.body, Charsets.UTF_8))
        repeat(3) {
            try {
                val c = URL("${base(svc)}/api/reply").openConnection() as HttpURLConnection
                c.requestMethod = "POST"; c.doOutput = true
                c.connectTimeout = 15_000; c.readTimeout = 30_000
                c.setRequestProperty("Authorization", "Bearer $token")
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(out.toString().toByteArray()) }
                if (c.responseCode == 200) return
            } catch (_: Exception) {}
            Thread.sleep(1000)
        }
    }

    private fun set(s: String) { if (s != status) { status = s; onChange?.invoke() } }
}
