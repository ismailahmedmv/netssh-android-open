package com.picad.netssh

import com.sun.jna.platform.win32.Crypt32Util
import com.sun.jna.platform.win32.WinCrypt
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Windows DPAPI: only this Windows user, on this computer, can decrypt. */
object WindowsProtector : Protector {
    // Fixed forever: changing it makes every saved secret unreadable.
    private val entropy = "com.picad.netssh/secrets/v1".toByteArray()
    override fun protect(plain: ByteArray): ByteArray = Crypt32Util.cryptProtectData(plain, entropy, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN, "NET SSH", null)
    override fun unprotect(sealed: ByteArray): ByteArray = Crypt32Util.cryptUnprotectData(sealed, entropy, WinCrypt.CRYPTPROTECT_UI_FORBIDDEN, null)
}

/** For development on Linux and Mac only: AES-GCM with a key in a file that only the owner can read. Refuses to run on Windows. */
class DevProtector internal constructor(keyFile: File, windows: Boolean) : Protector {
    constructor(keyFile: File) : this(keyFile, AppDirs.isWindows)
    private val key: SecretKeySpec
    init {
        check(!windows) { "DevProtector is not for Windows." }
        if (!keyFile.exists()) {
            keyFile.absoluteFile.parentFile.mkdirs()
            val attr = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
            Files.newByteChannel(keyFile.toPath(), setOf(CREATE_NEW, WRITE), attr).use { it.write(java.nio.ByteBuffer.wrap(random(32))) }
        }
        key = SecretKeySpec(keyFile.readBytes().also { check(it.size == 32) { "${keyFile.name} is damaged." } }, "AES")
    }
    private fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }
    override fun protect(plain: ByteArray): ByteArray {
        val iv = random(12); val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        return iv + c.doFinal(plain)
    }
    override fun unprotect(sealed: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, 12))
        return c.doFinal(sealed, 12, sealed.size - 12)
    }
}

/** The protector for this computer: always DPAPI on Windows. */
fun protectorFor(dir: File): Protector = if (AppDirs.isWindows) WindowsProtector else DevProtector(File(dir, "dev.key"))
