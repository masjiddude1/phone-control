package com.phonecontrol.mcp

import android.content.Context

/**
 * Safety rules enforced by the phone itself, no matter what the AI is told.
 * Banking, payment, crypto and trading apps are completely off-limits:
 * the AI can't see, tap or type in them, and can't open them.
 */
object Guard {
    private val blockedPackages = listOf(
        "com.squareup.cash", "com.venmo", "com.paypal", "com.zellepay", "com.coinbase", "com.robinhood",
        "com.chase", "com.wf.wellsfargo", "com.infonow.bofa", "com.konylabs.capitalone", "com.discoverfinancial",
        "com.americanexpress", "com.citi", "com.usaa", "com.sofi", "com.onedebit.chime", "org.dayup.stocks",
        "com.fidelity", "com.schwab", "com.binance", "com.crypto.exchange", "com.google.android.apps.walletnfcrel",
        "com.google.android.apps.nbu.paisa", "com.samsung.android.spay", "com.apple.android.cash", "com.etrade",
        "com.webull", "com.kraken", "io.metamask", "com.wallet.crypto"
    )
    private val blockedWords = listOf("bank", "wallet", "pay", "credit union", "crypto", "invest", "trading", "brokerage", "finance")

    fun isBlocked(ctx: Context, pkg: String?): Boolean {
        if (pkg.isNullOrEmpty()) return false
        val p = pkg.lowercase()
        if (blockedPackages.any { p.startsWith(it) }) return true
        if (Regex("bank|wallet|pay|crypto|trade|invest|finance|credit").containsMatchIn(p) && !p.startsWith("com.android.") ) return true
        val label = try {
            ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString().lowercase()
        } catch (_: Exception) { "" }
        return blockedWords.any { label.contains(it) }
    }

    /** Password managers / autofill providers: only the owner may pick a saved login. */
    private val autofillPackages = listOf(
        "com.google.android.gms", "com.x8bit.bitwarden", "com.samsung.android.samsungpass", "com.lastpass",
        "com.agilebits.onepassword", "com.dashlane", "keepass", "com.kunzisoft", "com.callpod.android_apps.keeper",
        "com.nordpass", "com.avira.passwordmanager", "proton.android.pass", "com.enpass"
    )
    fun isAutofill(pkg: String?) = pkg != null && autofillPackages.any { pkg.startsWith(it) || pkg.contains(it) }

    /** The Phone Control app itself: the AI may look but never change its settings. */
    fun isSelf(ctx: Context, pkg: String?) = pkg == ctx.packageName

    // ---- failed-key watch
    private val failures = ArrayDeque<Long>()
    @Volatile var alerted = false
    @Synchronized fun recordBadKey(): Int {
        val now = System.currentTimeMillis()
        failures.addLast(now)
        while (failures.isNotEmpty() && now - failures.first() > 10 * 60_000) failures.removeFirst()
        return failures.size
    }
}
