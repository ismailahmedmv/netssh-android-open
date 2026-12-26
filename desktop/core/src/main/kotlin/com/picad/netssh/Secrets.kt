package com.picad.netssh

import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.Base64

/** Encrypts and decrypts bytes with a key that only this Windows user has. */
interface Protector { fun protect(plain: ByteArray): ByteArray; fun unprotect(sealed: ByteArray): ByteArray }

/**
 * Passwords, private keys, passphrases and sync keys, by account name ("host-pw-<id>", "key-<id>", ...).
 * One file, secrets.json: account -> base64 of the protected value. Safe to use from any thread.
 */
object Secrets {
    private lateinit var file: File
    private lateinit var protector: Protector
    private var sealed: Map<String, String> = emptyMap()

    /** Called after a host password or private key changed (sync uses it: the vault itself may not have changed). */
    @Volatile var onChange: (() -> Unit)? = null

    /** A file that can't be read is moved to secrets-unreadable-<time>.json, never overwritten. */
    @Synchronized fun init(dir: File, protector: Protector) {
        dir.mkdirs(); file = File(dir, "secrets.json"); this.protector = protector
        sealed = if (!file.exists()) emptyMap() else runCatching { Json.decodeFromString<Map<String, String>>(file.readText()) }.getOrElse {
            Files.move(file.toPath(), File(dir, "secrets-unreadable-${System.currentTimeMillis()}.json").toPath(), ATOMIC_MOVE); emptyMap()
        }
    }

    /** Null or empty removes the secret. */
    fun set(account: String, value: String?) = setAll(mapOf(account to value))

    /** Several secrets with one write to disk. */
    fun setAll(values: Map<String, String?>) {
        val changed = synchronized(this) {
            val new = sealed.toMutableMap()
            val changed = values.filter { (account, v) -> if (v.isNullOrEmpty()) account in new else get(account) != v }
            if (changed.isEmpty()) return
            for ((account, v) in changed)
                if (v.isNullOrEmpty()) new.remove(account) else new[account] = Base64.getEncoder().encodeToString(protector.protect(v.toByteArray()))
            writeAtomic(file, Json.encodeToString(new)); sealed = new
            changed.keys
        }
        if (changed.any { it.startsWith("host-pw-") || it.startsWith("key-") }) onChange?.invoke()
    }

    /** Null if there is none, or it can't be decrypted (it's kept, see [unreadable]). */
    @Synchronized fun get(account: String): String? =
        sealed[account]?.let { runCatching { String(protector.unprotect(Base64.getDecoder().decode(it))) }.getOrNull() }

    @Synchronized fun has(account: String) = account in sealed
    /** Saved, but this Windows user can't decrypt it, for example after an administrator reset the Windows password. */
    @Synchronized fun unreadable(account: String) = has(account) && get(account) == null
}
