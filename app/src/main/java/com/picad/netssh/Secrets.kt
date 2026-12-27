package com.picad.netssh

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Secrets (passwords, private keys) encrypted with an AES-256-GCM key held in the Android Keystore. */
object Secrets {
    private const val ALIAS = "netssh-secrets"
    private lateinit var prefs: SharedPreferences

    fun init(ctx: Context) { prefs = ctx.getSharedPreferences("secrets", Context.MODE_PRIVATE) }

    /** Asking the Keystore takes some milliseconds each time, and a sync asks for every secret. */
    @Volatile private var known: SecretKey? = null
    private fun key(): SecretKey = known ?: synchronized(this) { known ?: load().also { known = it } }
    private fun load(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
        return g.generateKey()
    }

    fun set(account: String, value: String?) {
        if (value.isNullOrEmpty()) { prefs.edit().remove(account).apply(); return }
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key())
        val out = c.iv + c.doFinal(value.toByteArray())
        prefs.edit().putString(account, Base64.encodeToString(out, Base64.NO_WRAP)).apply()
    }

    /** Stored but can't be decrypted, for example after the Keystore key was lost. */
    fun unreadable(account: String) = prefs.contains(account) && get(account) == null

    fun get(account: String): String? {
        val b = prefs.getString(account, null)?.let { Base64.decode(it, Base64.NO_WRAP) } ?: return null
        return runCatching {
            val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12))
            String(c.doFinal(b, 12, b.size - 12))
        }.getOrNull()
    }
}
