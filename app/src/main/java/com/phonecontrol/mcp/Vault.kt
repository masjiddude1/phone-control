package com.phonecontrol.mcp

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The owner's saved logins. Passwords are encrypted with a key that lives in the phone's
 * secure hardware and can only be used right after a fingerprint / screen-lock check.
 * No tool ever returns a password to the AI: the app types it straight into the field.
 */
object Vault {
    private const val ALIAS = "phone_control_vault"
    private const val FILE = "vault"

    data class Entry(val id: String, val target: String, val label: String, val username: String, val iv: String, val ct: String)

    val supported get() = Build.VERSION.SDK_INT >= 30

    fun entries(ctx: Context): List<Entry> {
        val arr = JSONArray(ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString("entries", "[]"))
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Entry(o.getString("id"), o.getString("target"), o.getString("label"), o.getString("username"), o.getString("iv"), o.getString("ct"))
        }
    }

    private fun save(ctx: Context, list: List<Entry>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("target", it.target).put("label", it.label)
            .put("username", it.username).put("iv", it.iv).put("ct", it.ct)) }
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString("entries", arr.toString()).apply()
    }

    fun delete(ctx: Context, id: String) = save(ctx, entries(ctx).filter { it.id != id })

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(false)
            .apply {
                if (Build.VERSION.SDK_INT >= 30)
                    setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
            }
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    /** Cipher ready for encrypting; it only works after the owner authenticates with it. */
    fun encryptCipher(): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }

    fun decryptCipher(e: Entry): Cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(e.iv, Base64.NO_WRAP)))
    }

    /** Call with an authenticated cipher from encryptCipher(). */
    fun add(ctx: Context, cipher: Cipher, target: String, label: String, username: String, password: CharArray) {
        val bytes = String(password).toByteArray(Charsets.UTF_8)
        val ct = cipher.doFinal(bytes)
        bytes.fill(0); password.fill(' ')
        val e = Entry(UUID.randomUUID().toString(), target, label, username,
            Base64.encodeToString(cipher.iv, Base64.NO_WRAP), Base64.encodeToString(ct, Base64.NO_WRAP))
        save(ctx, entries(ctx) + e)
    }

    /** Call with an authenticated cipher from decryptCipher(e). Caller must wipe the result. */
    fun reveal(cipher: Cipher, e: Entry): CharArray {
        val bytes = cipher.doFinal(Base64.decode(e.ct, Base64.NO_WRAP))
        val chars = String(bytes, Charsets.UTF_8).toCharArray()
        bytes.fill(0)
        return chars
    }

    // ------------------------------------------------------------ fill handshake with FillActivity

    class Result(val username: String?, val password: CharArray?)

    @Volatile private var latch: CountDownLatch? = null
    @Volatile private var result: Result? = null
    @Volatile var requestTarget: String = ""
    @Volatile var requestLabel: String = ""

    /** Opens the owner-only picker and waits for a fingerprint-approved login (or null). */
    fun requestFill(ctx: Context, targetPkg: String, label: String): Result? {
        val l = CountDownLatch(1)
        latch = l; result = null; requestTarget = targetPkg; requestLabel = label
        val i = android.content.Intent(ctx, FillActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_NO_HISTORY)
        ctx.startActivity(i)
        l.await(120, TimeUnit.SECONDS)
        latch = null
        return result
    }

    fun complete(r: Result?) {
        result = r
        latch?.countDown()
    }

    // ------------------------------------------------------------ failed-login limit
    private val attempts = HashMap<String, MutableList<Long>>()
    /** Records an attempt; returns how many in the last 15 minutes (including this one). */
    @Synchronized fun recordAttempt(target: String): Int {
        val now = System.currentTimeMillis()
        val list = attempts.getOrPut(target) { mutableListOf() }
        list.removeAll { now - it > 15 * 60_000 }
        list.add(now)
        return list.size
    }
    @Synchronized fun resetAttempts(target: String) { attempts.remove(target) }
}
