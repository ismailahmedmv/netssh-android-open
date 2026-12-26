package com.picad.netssh

import android.content.Context
import android.content.pm.ApplicationInfo
import io.sentry.Sentry
import io.sentry.SentryEvent
import io.sentry.android.core.SentryAndroid

/**
 * Crash and error reporting (Sentry), built so that no personal data leaves the device.
 *
 * Sent: stack trace, exception type, scrubbed error message, app version, Android version, device model, locale, ANRs and
 * the device's state (such as free memory, battery level and Wi-Fi or cellular). At each start, a session with a random install ID.
 * Never sent: hostnames, IPs, usernames, labels, keys, passwords, terminal text, file paths, emails, the device name,
 * breadcrumbs, screenshots or view hierarchies.
 *
 * Off when there is no key (sentry.properties, see build.gradle.kts), in debug builds, and when the user turns off
 * Settings > Security > Send crash reports. Auto-init is disabled in the manifest so nothing starts before this.
 */
object CrashReporting {
    private const val DSN = BuildConfig.SENTRY_DSN
    /** The app was built with a key. Without one nothing is ever sent, and Settings doesn't show the switch. */
    val hasKey = DSN.isNotBlank()

    @Volatile private var vaultStrings: List<String> = emptyList()
    @Volatile private var started = false

    /** Call at launch after Vault.init, and again whenever the setting changes. */
    fun apply(ctx: Context) {
        rememberVaultStrings()
        val debug = ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        val wanted = Vault.s.settings.sendCrashReports && hasKey && !debug
        if (wanted && !started) start(ctx) else if (!wanted && started) { Sentry.close(); started = false }
    }

    /** Keeps a copy of the strings that must never appear in a report. Called on each vault save. */
    fun rememberVaultStrings() {
        val v = Vault.s
        vaultStrings = (v.hosts.flatMap { listOf(it.hostname, it.username, it.label, it.group) } +
            v.keys.map { it.label } + v.knownHosts.map { it.host } + v.forwards.flatMap { listOf(it.label, it.remoteHost) })
            .filter { it.length >= 2 }.distinct().sortedByDescending { it.length }
    }

    private fun start(ctx: Context) {
        SentryAndroid.init(ctx) { o ->
            o.dsn = DSN
            o.environment = "production"
            o.isSendDefaultPii = false
            // Only crashes, errors and ANRs. No tracing, replay, screenshots or view hierarchy.
            o.tracesSampleRate = null
            o.isEnableAutoActivityLifecycleTracing = false
            o.isEnableUserInteractionTracing = false
            o.sessionReplay.sessionSampleRate = 0.0
            o.sessionReplay.onErrorSampleRate = 0.0
            o.isAttachScreenshot = false
            o.isAttachViewHierarchy = false
            o.isAnrEnabled = true
            o.isEnableRootCheck = false
            o.isCollectExternalStorageContext = false
            // No breadcrumbs at all: they can carry host names and screen text.
            o.maxBreadcrumbs = 0
            o.isEnableUserInteractionBreadcrumbs = false
            o.isEnableActivityLifecycleBreadcrumbs = false
            o.isEnableAppLifecycleBreadcrumbs = false
            o.isEnableSystemEventBreadcrumbs = false
            o.isEnableAppComponentBreadcrumbs = false
            o.isEnableNetworkEventBreadcrumbs = false
            o.setBeforeBreadcrumb { _, _ -> null }
            o.setBeforeSend { e, _ -> scrub(e) }
        }
        started = true
    }

    /** Removes everything that could identify the user, their servers or their data. */
    fun scrub(e: SentryEvent): SentryEvent {
        e.user = null
        e.serverName = null
        e.request = null
        e.setExtras(null)
        e.breadcrumbs = null
        e.message?.let { m -> m.formatted = m.formatted?.let(::clean); m.message = m.message?.let(::clean); m.params = null }
        e.exceptions?.forEach { x -> x.value = x.value?.let(::clean) }
        // A "not responding" report lists all threads, and the SSH library names its own sshj-<what it does>-<server>-<time>.
        e.threads?.forEach { t -> t.name = t.name?.let { clean(it.replace(sshThread, "$1")) } }
        e.contexts.device?.apply { name = null; id = null; timezone = null; bootTime = null }
        for (k in e.contexts.keys().toList()) if (k !in setOf("os", "device", "app", "runtime")) e.contexts.remove(k)
        return e
    }

    private val sshThread = Regex("""^(sshj-\w*)-.*""", RegexOption.DOT_MATCHES_ALL)

    private val patterns = listOf(
        """[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+""",                                    // email, user@host
        """\b\d{1,3}(?:\.\d{1,3}){3}(?::\d+)?\b""",                                // IPv4[:port]
        """(?:[0-9A-Fa-f]{0,4}:){2,7}[0-9A-Fa-f]{1,4}""",                          // IPv6
        """[a-zA-Z][a-zA-Z0-9+.-]*://\S+""",                                        // URLs
        """(?:/data|/storage|/sdcard|/home|/root|/Users)/\S*""",                   // file paths
        """\b[a-z0-9-]+(?:\.[a-z0-9-]+)*\.(?:local|lan|home|internal|[a-z]{2,24})\b""", // lowercase host names
        """-----BEGIN[\s\S]*?(?:-----END[^-]*-----|$)""",                          // PEM blocks
        """\b(?:ssh-(?:rsa|ed25519|dss)|ecdsa-sha2-\S+)\s+\S+""",                   // public keys
        """[A-Za-z0-9+/=]{40,}""",                                                  // long base64
    ).map { Regex(it) }

    /** A two-letter name, such as a server called "pi", only counts as a whole word. Otherwise "ping" would go too. */
    internal fun redact(text: String, name: String) =
        if (name.length > 2) text.replace(name, "[redacted]", ignoreCase = true)
        else text.replace(Regex("(?<![A-Za-z0-9])" + Regex.escape(name) + "(?![A-Za-z0-9])", RegexOption.IGNORE_CASE), "[redacted]")

    fun clean(text: String): String {
        var t = text
        for (s in vaultStrings) t = redact(t, s)
        for (p in patterns) t = p.replace(t, "[redacted]")
        return t
    }
}
