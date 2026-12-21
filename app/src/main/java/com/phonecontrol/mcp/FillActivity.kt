package com.phonecontrol.mcp

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import javax.crypto.Cipher

/** Shows the owner's fingerprint / screen-lock prompt bound to a vault cipher. */
object Biometric {
    fun authenticate(activity: Activity, title: String, subtitle: String, cipher: Cipher,
                     onOk: (Cipher) -> Unit, onFail: (String) -> Unit) {
        if (!Vault.supported) { onFail("Saved logins need Android 11 or newer."); return }
        val prompt = BiometricPrompt.Builder(activity)
            .setTitle(title)
            .setSubtitle(subtitle)
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            .build()
        prompt.authenticate(BiometricPrompt.CryptoObject(cipher), CancellationSignal(), activity.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val c = result.cryptoObject?.cipher
                    if (c != null) onOk(c) else onFail("No key")
                }
                override fun onAuthenticationError(code: Int, msg: CharSequence) { onFail(msg.toString()) }
            })
    }
}

/**
 * Owner-only screen: "Claude wants to sign in to X". The owner picks a saved login and
 * approves with a fingerprint; the password goes straight to the field, never to the AI.
 * The AI is locked out of all actions while this screen is open.
 */
class FillActivity : Activity() {
    private var answered = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        val target = Vault.requestTarget
        val all = Vault.entries(this)
        // Website logins match the site or any of its subdomains (m.instagram.com → instagram.com).
        val matching = all.filter { it.target == target ||
            (target.startsWith("web:") && it.target.startsWith("web:") && target.removePrefix("web:").endsWith("." + it.target.removePrefix("web:"))) }
        val others = all.filter { it.target != target }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(20))
            setBackgroundColor(Color.parseColor("#F6F4EF"))
        }
        root.addView(TextView(this).apply {
            text = "Claude wants to sign in to ${Vault.requestLabel}"
            textSize = 20f; setTextColor(Color.parseColor("#1F2A44")); typeface = Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = (if (target.startsWith("web:")) "Check the website name above is the real one before you continue. " else "") +
                "Pick a login, then confirm with your fingerprint. The password is typed in for you; Claude never sees it."
            textSize = 14f; setTextColor(Color.parseColor("#5B6478")); setPadding(0, dp(6), 0, dp(14))
        })
        if (all.isEmpty()) root.addView(TextView(this).apply {
            text = "No saved logins yet. Add them in Phone Control → Saved logins."
            textSize = 15f; setTextColor(Color.parseColor("#B3261E"))
        })
        fun section(title: String, list: List<Vault.Entry>) {
            if (list.isEmpty()) return
            root.addView(TextView(this).apply {
                text = title; textSize = 13f; setTextColor(Color.parseColor("#C9781A")); typeface = Typeface.DEFAULT_BOLD
                setPadding(0, dp(8), 0, dp(4))
            })
            list.forEach { e -> root.addView(entryButton(e)) }
        }
        section("For this app", matching)
        section(if (matching.isEmpty()) "Your saved logins" else "Other saved logins", others)
        root.addView(Button(this).apply {
            text = "Cancel"; isAllCaps = false
            setOnClickListener { finishWith(null) }
        })
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun entryButton(e: Vault.Entry) = Button(this).apply {
        text = "${e.label}\n${e.username}"
        isAllCaps = false; textSize = 15f; setTextColor(Color.WHITE)
        background = GradientDrawable().apply { setColor(Color.parseColor("#1F2A44")); cornerRadius = dp(10).toFloat() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, dp(4), 0, dp(4)) }
        setOnClickListener {
            val cipher = try { Vault.decryptCipher(e) } catch (ex: Exception) {
                android.widget.Toast.makeText(this@FillActivity, "Can't unlock: ${ex.message}", android.widget.Toast.LENGTH_LONG).show(); return@setOnClickListener
            }
            Biometric.authenticate(this@FillActivity, "Sign in to ${Vault.requestLabel}", "Using ${e.username}", cipher,
                onOk = { c ->
                    val pw = try { Vault.reveal(c, e) } catch (_: Exception) { null }
                    finishWith(if (pw != null) Vault.Result(e.username, pw) else null)
                },
                onFail = { /* stay on screen so the owner can retry or cancel */ })
        }
    }

    private fun finishWith(r: Vault.Result?) {
        if (answered) return
        answered = true
        Vault.complete(r)
        finishAndRemoveTask()
    }

    override fun onDestroy() {
        if (!answered) { answered = true; Vault.complete(null) }
        super.onDestroy()
    }
}

/** Small helper so the main screen can list installed apps for the "Add login" picker. */
fun launchableAppsOf(ctx: Context): List<Pair<String, String>> {
    val i = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
    @Suppress("DEPRECATION")
    return ctx.packageManager.queryIntentActivities(i, 0)
        .map { it.loadLabel(ctx.packageManager).toString() to it.activityInfo.packageName }
        .distinctBy { it.second }.sortedBy { it.first.lowercase() }
}
