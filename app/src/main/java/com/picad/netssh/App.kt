package com.picad.netssh

import android.app.Application
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.Security

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Security.removeProvider("BC")
        Security.insertProviderAt(BouncyCastleProvider(), 1)
        Vault.init(this)
        Secrets.init(this); Account.load()
        CrashReporting.apply(this)
        SyncCenter.init(this)
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) seedForTesting()
    }

    /** Debug builds only: import a test key + sample hosts pushed via adb. */
    private fun seedForTesting() {
        val f = java.io.File(getExternalFilesDir(null), "seed.pem"); if (!f.exists() || Vault.s.hosts.isNotEmpty()) return
        val k = SshKey(label = "demo-ed25519", type = "ED25519", publicKey = "ssh-ed25519 AAAA")
        Secrets.set(k.secretAccount, f.readText()); f.delete()
        Vault.update { it.copy(keys = listOf(k, SshKey(label = "work-laptop", type = "RSA", publicKey = "ssh-rsa AAAA"), SshKey(label = "raspberry-pi", type = "ECDSA", publicKey = "ecdsa-sha2-nistp256 AAAA")),
            hosts = listOf(Host(label = "Demo Server", hostname = "203.0.113.10", username = "demo", keyId = k.id, group = "Production"),
                Host(label = "Web Server", hostname = "web.example.com", port = 2222, username = "deploy", group = "Production"),
                Host(label = "Home Router", hostname = "192.168.1.1", username = "admin", group = "Home"),
                Host(label = "Raspberry Pi", hostname = "pi.local", username = "pi", group = "Home")),
            snippets = listOf(Snippet(name = "Disk usage", script = "df -h"), Snippet(name = "System update", script = "sudo apt update && sudo apt upgrade -y"), Snippet(name = "Top processes", script = "ps aux --sort=-%cpu | head"))) }
    }
}
