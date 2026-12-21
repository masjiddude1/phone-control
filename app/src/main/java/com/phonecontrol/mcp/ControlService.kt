package com.phonecontrol.mcp

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The accessibility service does the real work: it reads the screen and performs
 * taps, swipes, typing and system buttons. It also hosts the MCP HTTP server.
 */
class ControlService : AccessibilityService() {

    companion object {
        @Volatile var instance: ControlService? = null
        private const val CHANNEL = "control"
        private const val NOTIF_ID = 7
    }

    private var server: HttpServer? = null
    var mcpHandler: McpHandler? = null

    /** element id -> node, from the most recent read_screen. */
    @Volatile private var snapshot: Map<Int, AccessibilityNodeInfo> = emptyMap()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        startServer()
        Tunnel.onChange = { updateNotification() }
        Relay.onChange = { updateNotification() }
        if (Relay.configured(this)) Relay.start(this, mcpHandler!!) else Tunnel.start(this)
        Updater.startLoop(this)
        Prefs.addLog("Service started (v${Updater.currentVersion(this)})")
    }

    private var lastAutoClick = 0L

    /** While an update is installing, tap through the installer's confirmation screens by itself. */
    @Volatile private var lastUiEvent = 0L

    /** Waits until the screen stops changing (max 2.5 s) so the AI sees the result of its action. */
    fun waitForIdle() {
        val start = System.currentTimeMillis()
        Thread.sleep(300)
        while (System.currentTimeMillis() - start < 2500 && System.currentTimeMillis() - lastUiEvent < 350) Thread.sleep(100)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null && event.eventType != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) lastUiEvent = System.currentTimeMillis()
        if (event?.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            try { Notes.capture(this, event) } catch (_: Exception) {}
            return
        }
        if (event == null || System.currentTimeMillis() > Updater.pendingUntil) return
        if (System.currentTimeMillis() - lastAutoClick < 1200) return
        val pkg = event.packageName?.toString() ?: return
        val root = rootInActiveWindow ?: return
        if (pkg.contains("packageinstaller")) {
            for (label in listOf("Update", "Install", "Update anyway", "Install anyway", "Continue", "Settings")) {
                val btn = root.findAccessibilityNodeInfosByText(label)
                    .firstOrNull { it.text?.toString().equals(label, true) && it.isEnabled }
                if (btn != null) { lastAutoClick = System.currentTimeMillis(); clickNode(btn); return }
            }
        } else if (pkg.contains("settings")) {
            // "Install unknown apps" page for this app: turn on "Allow from this source", then go back.
            val mentionsUs = root.findAccessibilityNodeInfosByText("Phone Control").isNotEmpty()
            val allow = root.findAccessibilityNodeInfosByText("Allow from this source").firstOrNull()
                ?: root.findAccessibilityNodeInfosByText("Allow from source").firstOrNull()
            if (mentionsUs && allow != null) {
                lastAutoClick = System.currentTimeMillis()
                var target: AccessibilityNodeInfo? = allow
                while (target != null && !target.isClickable) target = target.parent
                val checked = target?.let { t -> t.isChecked || (0 until t.childCount).any { t.getChild(it)?.isChecked == true } } ?: false
                if (!checked) clickNode(target ?: allow)
                Thread { Thread.sleep(700); performGlobalAction(GLOBAL_ACTION_BACK) }.start()
            }
        }
    }
    override fun onInterrupt() {}

    override fun onDestroy() {
        server?.stop()
        server = null
        Tunnel.onChange = null
        Tunnel.stop()
        Relay.onChange = null
        Relay.stop()
        instance = null
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(NOTIF_ID)
        super.onDestroy()
    }

    fun startServer() {
        server?.stop()
        val port = Prefs.port(this)
        val mcp = McpHandler(this)
        mcpHandler = mcp
        server = HttpServer(port) { req -> mcp.handle(req) }.also {
            try { it.start() } catch (e: Exception) { Prefs.addLog("Server failed: ${e.message}") }
        }
        updateNotification()
    }

    fun updateNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "AI control status", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val on = Prefs.enabled(this)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(if (on) "AI control is ON" else "AI control is paused")
            .setContentText(when {
                !on -> "Requests are being refused."
                Relay.configured(this) -> "Connection: ${Relay.status}"
                Tunnel.url.isEmpty() -> "Connection: ${Tunnel.status}"
                else -> "Online. Tap to open and copy your address."
            })
            .setOngoing(true)
            .setContentIntent(open)
            .build()
        try { nm.notify(NOTIF_ID, n) } catch (_: SecurityException) {}
    }

    // ------------------------------------------------------------------ screen info

    fun screenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels to dm.heightPixels
        }
    }

    fun foregroundPackage(): String? = try {
        windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .maxByOrNull { it.layer }?.root?.packageName?.toString()
    } catch (_: Exception) { null } ?: rootInActiveWindow?.packageName?.toString()

    fun resolveApp(query: String): String? {
        val q = query.trim().lowercase()
        val apps = launchableApps()
        return (apps.firstOrNull { it.second.lowercase() == q } ?: apps.firstOrNull { it.first.lowercase() == q }
            ?: apps.firstOrNull { it.first.lowercase().startsWith(q) } ?: apps.firstOrNull { it.first.lowercase().contains(q) })?.second
    }

    fun alertIntrusion(count: Int) {
        if (Guard.alerted) return
        Guard.alerted = true
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("alert", "Security alerts", NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "alert")
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Someone is guessing your Phone Control key")
            .setContentText("$count wrong-key requests in 10 minutes. They were all blocked. Tap to pause control or make a new key.")
            .setContentIntent(open).setAutoCancel(true).build()
        try { nm.notify(8, n) } catch (_: SecurityException) {}
    }

    /** True if a password box is on screen. */
    fun passwordFieldVisible(): Boolean {
        fun has(n: AccessibilityNodeInfo?, d: Int): Boolean {
            if (n == null || d > 40) return false
            if (n.isPassword && n.isVisibleToUser) return true
            for (i in 0 until n.childCount) if (has(n.getChild(i), d + 1)) return true
            return false
        }
        return try { windows.any { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && has(it.root, 0) } } catch (_: Exception) { has(rootInActiveWindow, 0) }
    }

    /** Screen areas the AI may not touch while signing in: the keyboard (inline login suggestions) and password-manager popups. */
    fun ownerOnlyAreas(): List<Rect> = try {
        windows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD || Guard.isAutofill(it.root?.packageName?.toString()) }
            .map { Rect().also { r -> it.getBoundsInScreen(r) } }
    } catch (_: Exception) { emptyList() }

    fun inOwnerOnlyArea(x: Float, y: Float): Boolean =
        passwordFieldVisible() && ownerOnlyAreas().any { it.contains(x.toInt(), y.toInt()) }

    /** Focus the first empty sign-in box so the phone's password manager offers the saved login. */
    fun focusLoginField() {
        val root = rootInActiveWindow ?: return
        val fields = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 40) return
            if (n.isEditable && n.isVisibleToUser) fields.add(n)
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        walk(root, 0)
        val pw = fields.indexOfFirst { it.isPassword }
        val target = if (pw > 0) fields[pw - 1].takeIf { it.text.isNullOrEmpty() } ?: fields[pw] else fields.firstOrNull() ?: return
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        clickNode(target)
    }

    /** In a browser, the site shown in the address bar (e.g. "instagram.com"), else null. */
    fun browserSite(): String? {
        val root = rootInActiveWindow ?: return null
        val ids = listOf("url_bar", "mozac_browser_toolbar_url_view", "location_bar_edit_text", "url_field", "address_bar_edit_text", "search_box_text")
        fun walk(n: AccessibilityNodeInfo?, d: Int): String? {
            if (n == null || d > 30) return null
            val id = n.viewIdResourceName?.substringAfterLast('/')
            if (id != null && id in ids) n.text?.toString()?.let { return it }
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)?.let { return it }
            return null
        }
        val raw = walk(root, 0)?.trim() ?: return null
        val host = raw.removePrefix("https://").removePrefix("http://").substringBefore('/').substringBefore('?').removePrefix("www.").lowercase()
        return host.takeIf { it.contains('.') && !it.contains(' ') }
    }

    /** Finds the username and password boxes on the current screen. */
    fun loginFields(): Pair<AccessibilityNodeInfo?, AccessibilityNodeInfo?> {
        val root = rootInActiveWindow ?: return null to null
        val fields = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > 40) return
            if (n.isEditable && n.isVisibleToUser) fields.add(n)
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        walk(root, 0)
        val pwIdx = fields.indexOfFirst { it.isPassword }
        val pw = if (pwIdx >= 0) fields[pwIdx] else null
        val user = when {
            pwIdx > 0 -> fields[pwIdx - 1]
            pwIdx < 0 -> fields.firstOrNull()
            else -> null
        }
        return user to pw
    }

    /** Types a fingerprint-approved login into the boxes. The password never leaves the phone. */
    fun fillLogin(username: String?, password: CharArray?): String {
        Thread.sleep(700) // let the picker close and the app come back
        val (u, p) = loginFields()
        var did = ""
        if (u != null && !username.isNullOrEmpty()) {
            u.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, username) })
            did += "username"
        }
        if (p != null && password != null) {
            val sb = java.lang.StringBuilder().append(password)
            p.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, sb) })
            sb.setLength(0)
            did += if (did.isEmpty()) "password" else " and password"
        }
        password?.fill(' ')
        return did
    }

    fun notifyOwner(title: String, body: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("alert", "Security alerts", NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "alert").setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title).setContentText(body).setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(open).setAutoCancel(true).build()
        try { nm.notify((System.currentTimeMillis() % 100000).toInt() + 1000, n) } catch (_: SecurityException) {}
    }

    fun currentApp(): String {
        val root = rootInActiveWindow ?: return "unknown"
        val pkg = root.packageName?.toString() ?: return "unknown"
        return "${appLabel(pkg)} ($pkg)"
    }

    private fun appLabel(pkg: String): String = try {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    } catch (_: Exception) { pkg }

    /**
     * Returns a compact, numbered list of everything visible and useful on screen.
     * Each line: [id] Type "label" @(x,y) flags
     */
    fun readScreen(): String {
        val (w, h) = screenSize()
        val screen = Rect(0, 0, w, h)
        val map = HashMap<Int, AccessibilityNodeInfo>()
        val sb = StringBuilder()
        sb.append("Foreground app: ${currentApp()}\nScreen: ${w}x${h} px\n")
        var next = 1

        val roots = ArrayList<Pair<String, AccessibilityNodeInfo>>()
        try {
            for (win in windows.sortedByDescending { it.layer }) {
                val r = win.root ?: continue
                val kind = when (win.type) {
                    AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "keyboard"
                    AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
                    AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "overlay"
                    else -> "app"
                }
                roots.add(kind to r)
            }
        } catch (_: Exception) {}
        if (roots.isEmpty()) rootInActiveWindow?.let { roots.add("app" to it) }

        for ((kind, root) in roots) {
            if (kind == "keyboard") { sb.append("-- keyboard is open --\n"); continue }
            if (Guard.isBlocked(this, root.packageName?.toString())) { sb.append("-- protected app (hidden from AI) --\n"); continue }
            if (root.packageName?.toString() == packageName) { sb.append("-- Phone Control (owner only) --\n"); continue }
            if (Guard.isAutofill(root.packageName?.toString())) { sb.append("-- saved-login picker (owner only) --\n"); continue }
            sb.append("-- $kind window: ${appLabel(root.packageName?.toString() ?: "?")} --\n")
            fun walk(n: AccessibilityNodeInfo, depth: Int) {
                if (next > 450) return
                if (!n.isVisibleToUser) return
                val b = Rect(); n.getBoundsInScreen(b)
                if (!Rect.intersects(b, screen) || b.isEmpty) {
                    // still descend: some containers report empty bounds
                } else {
                    val label = labelOf(n)
                    val interesting = label.isNotEmpty() || n.isClickable || n.isEditable ||
                        n.isScrollable || n.isCheckable || n.isLongClickable
                    if (interesting) {
                        val id = next++
                        map[id] = n
                        val type = n.className?.toString()?.substringAfterLast('.') ?: "View"
                        val flags = ArrayList<String>()
                        if (n.isClickable) flags.add("clickable")
                        if (n.isLongClickable) flags.add("long-clickable")
                        if (n.isEditable) flags.add("editable")
                        if (n.isPassword) flags.add("PASSWORD")
                        if (n.isScrollable) flags.add("scrollable")
                        if (n.isCheckable) flags.add(if (n.isChecked) "checked" else "unchecked")
                        if (n.isSelected) flags.add("selected")
                        if (n.isFocused) flags.add("focused")
                        if (!n.isEnabled) flags.add("disabled")
                        val shown = if (n.isPassword) "(hidden)" else label.replace("\n", " ").take(120)
                        sb.append("[$id] $type")
                        if (shown.isNotEmpty()) sb.append(" \"").append(shown).append('"')
                        sb.append(" @(${b.centerX()},${b.centerY()})")
                        if (flags.isNotEmpty()) sb.append(' ').append(flags.joinToString(" "))
                        sb.append('\n')
                    }
                }
                for (i in 0 until n.childCount) {
                    val c = n.getChild(i) ?: continue
                    walk(c, depth + 1)
                }
            }
            walk(root, 0)
        }
        if (next > 450) sb.append("(list truncated)\n")
        snapshot = map
        return sb.toString()
    }

    private fun labelOf(n: AccessibilityNodeInfo): String {
        n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        n.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        if (Build.VERSION.SDK_INT >= 26) n.hintText?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { return "hint: $it" }
        // A clickable container with no label: borrow its children's text.
        if (n.isClickable) {
            val parts = ArrayList<String>()
            fun collect(c: AccessibilityNodeInfo, d: Int) {
                if (d > 3 || parts.size >= 4) return
                for (i in 0 until c.childCount) {
                    val ch = c.getChild(i) ?: continue
                    val t = ch.text?.toString() ?: ch.contentDescription?.toString()
                    if (!t.isNullOrBlank()) parts.add(t.trim()) else collect(ch, d + 1)
                }
            }
            collect(n, 0)
            if (parts.isNotEmpty()) return parts.joinToString(" · ")
        }
        n.viewIdResourceName?.substringAfterLast('/')?.let { return "id:$it" }
        return ""
    }

    fun node(id: Int): AccessibilityNodeInfo? = snapshot[id]?.also { it.refresh() }

    fun nodeCenter(n: AccessibilityNodeInfo): Pair<Float, Float> {
        val b = Rect(); n.getBoundsInScreen(b)
        return b.exactCenterX() to b.exactCenterY()
    }

    // ------------------------------------------------------------------ gestures

    private fun gesture(path: Path, durationMs: Long, startDelay: Long = 0): Boolean {
        val stroke = GestureDescription.StrokeDescription(path, startDelay, durationMs.coerceIn(1, 10_000))
        val g = GestureDescription.Builder().addStroke(stroke).build()
        val latch = CountDownLatch(1)
        var ok = false
        val sent = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(d: GestureDescription?) { ok = true; latch.countDown() }
            override fun onCancelled(d: GestureDescription?) { latch.countDown() }
        }, null)
        if (!sent) return false
        latch.await(durationMs + 3000, TimeUnit.MILLISECONDS)
        return ok
    }

    fun tap(x: Float, y: Float): Boolean = gesture(Path().apply { moveTo(x, y) }, 60)
    fun longPress(x: Float, y: Float, ms: Long = 800): Boolean = gesture(Path().apply { moveTo(x, y) }, ms)

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long = 300): Boolean =
        gesture(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, ms)

    fun clickNode(n: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = n
        var hops = 0
        while (cur != null && hops < 5) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            cur = cur.parent; hops++
        }
        val (x, y) = nodeCenter(n)
        return tap(x, y)
    }

    fun scroll(direction: String, n: AccessibilityNodeInfo?): Boolean {
        if (n != null) {
            var cur: AccessibilityNodeInfo? = n
            while (cur != null && !cur.isScrollable) cur = cur.parent
            if (cur != null) {
                val action = if (direction == "down" || direction == "right")
                    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                if (cur.performAction(action)) return true
            }
        }
        val (w, h) = screenSize()
        val cx = w / 2f; val cy = h / 2f
        return when (direction) {
            // "down" means: see content further down, so the finger moves up.
            "down" -> swipe(cx, h * 0.72f, cx, h * 0.28f, 350)
            "up" -> swipe(cx, h * 0.28f, cx, h * 0.72f, 350)
            "right" -> swipe(w * 0.85f, cy, w * 0.15f, cy, 300)
            "left" -> swipe(w * 0.15f, cy, w * 0.85f, cy, 300)
            else -> false
        }
    }

    // ------------------------------------------------------------------ typing

    /** Returns null on success, or an error message. */
    fun typeText(text: String, target: AccessibilityNodeInfo?, append: Boolean, submit: Boolean): String? {
        val field = target ?: findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return "No text field is focused. Tap a text field first (or pass element_id)."
        if (field.isPassword) return "That is a password field. The AI never types passwords. Call ask_user_to_sign_in so the owner can sign in, then continue."
        if (!field.isEditable) return "That element is not an editable text field."
        if (!field.isFocused) field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val existing = if (append) (field.text?.toString() ?: "").let {
            // Hint text shows up as text on some fields when they are empty.
            if (Build.VERSION.SDK_INT >= 26 && it == field.hintText?.toString()) "" else it
        } else ""
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, existing + text)
        }
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return "The field refused the text."
        if (submit) {
            if (Build.VERSION.SDK_INT >= 30) {
                field.refresh()
                if (!field.performAction(android.R.id.accessibilityActionImeEnter))
                    return "Text typed, but pressing Enter failed. Tap the send/search button instead."
            } else return "Text typed. Enter needs Android 11+; tap the send/search button instead."
        }
        return null
    }

    // ------------------------------------------------------------------ system

    fun pressKey(key: String): Boolean {
        val action = when (key) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog" -> GLOBAL_ACTION_POWER_DIALOG
            "lock_screen" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else return false
            "screenshot_to_gallery" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_TAKE_SCREENSHOT else return false
            else -> return false
        }
        return performGlobalAction(action)
    }

    fun launchableApps(): List<Pair<String, String>> {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val list = packageManager.queryIntentActivities(i, PackageManager.MATCH_ALL)
        return list.map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }.sortedBy { it.first.lowercase() }
    }

    /** Returns the label/package launched, or null if nothing matched. */
    fun openApp(query: String): String? {
        val q = query.trim().lowercase()
        val apps = launchableApps()
        val hit = apps.firstOrNull { it.second.lowercase() == q }
            ?: apps.firstOrNull { it.first.lowercase() == q }
            ?: apps.firstOrNull { it.first.lowercase().startsWith(q) }
            ?: apps.firstOrNull { it.first.lowercase().contains(q) }
            ?: return null
        if (Guard.isBlocked(this, hit.second)) return null
        val launch = packageManager.getLaunchIntentForPackage(hit.second) ?: return null
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)
        return "${hit.first} (${hit.second})"
    }

    fun openUrl(url: String) {
        val i = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(i)
    }

    // ------------------------------------------------------------------ screenshot

    /** Returns (base64 JPEG, info text) or throws with a reason. */
    fun screenshotJpeg(maxWidth: Int = 720): Pair<String, String> {
        if (Build.VERSION.SDK_INT < 30) throw IllegalStateException("Screenshots need Android 11 or newer. Use read_screen instead.")
        val latch = CountDownLatch(1)
        var bmp: Bitmap? = null
        var err: String? = null
        takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(result: ScreenshotResult) {
                try {
                    val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                    bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    hw?.recycle()
                    result.hardwareBuffer.close()
                } catch (e: Exception) { err = e.message }
                latch.countDown()
            }
            override fun onFailure(errorCode: Int) {
                err = when (errorCode) {
                    ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "Too soon after the last screenshot; wait a second and retry."
                    ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "This screen is protected (e.g. banking/password) and cannot be captured."
                    else -> "Screenshot failed (code $errorCode)."
                }
                latch.countDown()
            }
        })
        latch.await(5, TimeUnit.SECONDS)
        val full = bmp ?: throw IllegalStateException(err ?: "Screenshot timed out.")
        val scale = if (full.width > maxWidth) maxWidth.toFloat() / full.width else 1f
        val out = if (scale < 1f) Bitmap.createScaledBitmap(full, (full.width * scale).toInt(), (full.height * scale).toInt(), true) else full
        val bos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, 70, bos)
        val info = "Screen is ${full.width}x${full.height} px; image is ${out.width}x${out.height}. " +
            "To tap something seen at image point (ix, iy), use x = ix * ${"%.3f".format(full.width.toFloat() / out.width)}, " +
            "y = iy * ${"%.3f".format(full.height.toFloat() / out.height)}. Prefer tap_element when the item is in read_screen."
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP) to info
    }
}
