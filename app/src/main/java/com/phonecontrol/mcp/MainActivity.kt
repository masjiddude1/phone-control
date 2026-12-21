package com.phonecontrol.mcp

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val ink = Color.parseColor("#1F2A44")
    private val muted = Color.parseColor("#5B6478")
    private val accent = Color.parseColor("#C9781A")
    private val good = Color.parseColor("#1E7F4F")
    private val bad = Color.parseColor("#B3261E")

    private lateinit var statusText: TextView
    private lateinit var a11yButton: Button
    private lateinit var enabledSwitch: Switch
    private lateinit var urlText: TextView
    private lateinit var tunnelStatus: TextView
    private lateinit var logText: TextView
    private lateinit var vaultList: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() { refreshLog(); refreshUrl(); handler.postDelayed(this, 1500) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE, android.view.WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
            setBackgroundColor(Color.parseColor("#F6F4EF"))
        }
        val scroll = ScrollView(this).apply { addView(root); setBackgroundColor(Color.parseColor("#F6F4EF")) }

        root.addView(text("Phone Control", 26f, ink, bold = true))
        root.addView(text("Lets an AI you connect see and use this phone.", 15f, muted).also { it.setPadding(0, dp(2), 0, dp(16)) })

        // --- Step 1: accessibility
        val c1 = card(root, "1 · Turn on the service")
        statusText = text("", 15f, ink).also { c1.addView(it) }
        a11yButton = button("Open Accessibility settings") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.also { c1.addView(it) }
        c1.addView(text("Find “Phone Control (AI)” (sometimes under Installed apps / Downloaded apps) and switch it on. " +
            "If Android says the setting is restricted: open App info for Phone Control, tap ⋮ (top right), choose " +
            "“Allow restricted settings”, then try again.", 13f, muted))

        // --- Step 2: kill switch
        val c2 = card(root, "2 · Allow control")
        enabledSwitch = Switch(this).apply {
            text = "AI may control this phone"
            textSize = 16f
            setTextColor(ink)
            isChecked = Prefs.enabled(this@MainActivity)
            setOnCheckedChangeListener { _, on ->
                Prefs.setEnabled(this@MainActivity, on)
                ControlService.instance?.updateNotification()
                Prefs.addLog(if (on) "Control turned ON" else "Control PAUSED")
                refresh()
            }
        }
        c2.addView(enabledSwitch)
        c2.addView(text("Turn this off any time to instantly refuse every request.", 13f, muted))

        // --- Step 3: URL
        val c3 = card(root, "3 · Paste this into Claude")
        tunnelStatus = text("", 14f, muted).also { c3.addView(it) }
        urlText = text("", 14f, ink).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(0, dp(8), 0, dp(8))
        }
        c3.addView(urlText)
        c3.addView(button("Copy address") {
            if (!Relay.configured(this) && Tunnel.url.isEmpty()) Toast.makeText(this, "Not online yet. Wait a few seconds.", Toast.LENGTH_SHORT).show()
            else copy(connectorUrl())
        })
        c3.addView(text("In Claude: Settings → Connectors → Add custom connector → paste. " +
            "This address is permanent. " +
            "It contains your secret key, so don't share it.", 13f, muted))
        c3.addView(button("New secret key") { confirmRegenerate() })

        // --- Power button
        val cp = card(root, "Hold power to talk to Claude")
        cp.addView(text("Make Phone Control your digital assistant: holding the power button then opens the Claude app. " +
            "Tap the microphone and say what you want done. If your phone's power button opens a power menu instead, " +
            "turn on \u201cHold for assistant\u201d in Settings \u2192 System \u2192 Gestures \u2192 Press & hold power button.", 13f, muted))
        cp.addView(button("Choose digital assistant") {
            try { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) }
            catch (_: Exception) { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
        })

        // --- Saved logins
        val cv = card(root, "Saved logins")
        vaultList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        cv.addView(text("Encrypted on this phone. Each use needs your fingerprint, and Claude never sees the passwords.", 13f, muted))
        cv.addView(vaultList)
        cv.addView(button("Add login") { addLoginDialog() })

        // --- Log
        val c4 = card(root, "Recent activity")
        logText = text("", 12f, muted).apply { typeface = Typeface.MONOSPACE }
        c4.addView(logText)

        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        refresh()
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    private fun refresh() {
        val running = ControlService.instance != null
        statusText.text = if (running) "● Service is ON (port ${Prefs.port(this)})" else "● Service is OFF"
        statusText.setTextColor(if (running) good else bad)
        a11yButton.visibility = if (running) View.GONE else View.VISIBLE
        enabledSwitch.isChecked = Prefs.enabled(this)
        refreshUrl()
        refreshLog()
        refreshVault()
    }

    private fun refreshVault() {
        vaultList.removeAllViews()
        val list = Vault.entries(this)
        if (!Vault.supported) { vaultList.addView(text("Needs Android 11 or newer.", 14f, bad)); return }
        if (list.isEmpty()) vaultList.addView(text("None yet.", 14f, muted).also { it.setPadding(0, dp(6), 0, 0) })
        list.forEach { e ->
            vaultList.addView(text("• ${e.label} — ${e.username}   (hold to delete)", 15f, ink).apply {
                setPadding(0, dp(8), 0, dp(4))
                setOnLongClickListener {
                    AlertDialog.Builder(this@MainActivity).setTitle("Delete ${e.label}?")
                        .setPositiveButton("Delete") { _, _ -> Vault.delete(this@MainActivity, e.id); refreshVault() }
                        .setNegativeButton("Cancel", null).show(); true
                }
            })
        }
    }

    private fun addLoginDialog() {
        if (!Vault.supported) { Toast.makeText(this, "Needs Android 11 or newer", Toast.LENGTH_SHORT).show(); return }
        val apps = launchableAppsOf(this).filter { !Guard.isBlocked(this, it.second) && it.second != packageName }
        val names = listOf("A website…") + apps.map { it.first }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        val spinner = android.widget.Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, names)
        }
        val site = EditText(this).apply { hint = "Website name (e.g. instagram.com)"; setSingleLine() }
        val user = EditText(this).apply { hint = "Username or email"; setSingleLine() }
        val pass = EditText(this).apply {
            hint = "Password"; setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                site.visibility = if (pos == 0) View.VISIBLE else View.GONE
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }
        box.addView(text("App", 13f, muted)); box.addView(spinner); box.addView(site); box.addView(user); box.addView(pass)
        AlertDialog.Builder(this).setTitle("Add a login").setView(box)
            .setPositiveButton("Save") { _, _ ->
                val pos = spinner.selectedItemPosition
                val (target, label) = if (pos == 0) ("web:" + site.text.toString().trim().lowercase()) to site.text.toString().trim()
                    else apps[pos - 1].second to apps[pos - 1].first
                val pw = CharArray(pass.text.length).also { pass.text.getChars(0, pass.text.length, it, 0) }
                pass.text.clear()
                if (label.isEmpty() || pw.isEmpty()) { Toast.makeText(this, "Fill in every box", Toast.LENGTH_SHORT).show(); return@setPositiveButton }
                val cipher = try { Vault.encryptCipher() } catch (e: Exception) {
                    Toast.makeText(this, "Set a screen lock first (${e.message})", Toast.LENGTH_LONG).show(); return@setPositiveButton
                }
                Biometric.authenticate(this, "Save login", label, cipher,
                    onOk = { c -> Vault.add(this, c, target, label, user.text.toString().trim(), pw); refreshVault()
                        Toast.makeText(this, "Saved", Toast.LENGTH_SHORT).show() },
                    onFail = { msg -> pw.fill(' '); Toast.makeText(this, "Not saved: $msg", Toast.LENGTH_SHORT).show() })
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun connectorUrl(): String {
        val base = if (Relay.configured(this)) Relay.base(this) else Tunnel.url
        return "$base/mcp/${Prefs.token(this)}"
    }

    private fun refreshUrl() {
        val running = ControlService.instance != null
        val relay = Relay.configured(this)
        tunnelStatus.text = if (!running) "Turn on the service first." else "Connection: ${if (relay) Relay.status else Tunnel.status}"
        urlText.text = if (!relay && Tunnel.url.isEmpty()) "(waiting for address…)" else connectorUrl()
    }

    private fun refreshLog() {
        val lines = Prefs.logLines()
        logText.text = if (lines.isEmpty()) "Nothing yet." else lines.take(25).joinToString("\n")
    }

    private fun confirmRegenerate() {
        AlertDialog.Builder(this)
            .setTitle("Make a new secret key?")
            .setMessage("The old address stops working right away. You'll need to update the connector in Claude with the new address.")
            .setPositiveButton("New key") { _, _ ->
                Prefs.regenerateToken(this); Prefs.addLog("Secret key changed"); refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun copy(s: String) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("connector", s))
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }

    // ---- tiny view helpers
    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setLineSpacing(0f, 1.15f)
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 15f
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply { setColor(ink); cornerRadius = dp(10).toFloat() }
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(2), dp(8), dp(2), dp(8)) }
    }

    private fun card(parent: LinearLayout, title: String): LinearLayout {
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.WHITE); cornerRadius = dp(14).toFloat(); setStroke(dp(1), Color.parseColor("#E4E0D6"))
            }
        }
        c.addView(text(title, 17f, accent, bold = true).also { it.setPadding(0, 0, 0, dp(6)) })
        parent.addView(c, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 0, 0, dp(14)) })
        c.gravity = Gravity.START
        return c
    }
}
