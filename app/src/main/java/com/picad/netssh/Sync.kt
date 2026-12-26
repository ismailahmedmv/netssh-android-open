package com.picad.netssh

import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/** Backend settings (Supabase). Empty = sync not configured in this build. Same values are used by the iOS app. */
object SyncConfig {
    const val URL = "https://eodluarkjqjraknqukmq.supabase.co"          // e.g. https://xxxx.supabase.co
    const val ANON_KEY = "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJzdXBhYmFzZSIsInJlZiI6ImVvZGx1YXJranFqcmFrbnF1a21xIiwicm9sZSI6ImFub24iLCJpYXQiOjE3OTYyMDk4MzgsImV4cCI6MjExMTc4NTgzOH0.iCCRhZ89qWwDX_HLpfrX0Gi8vzU6Hi8CfTdYa_na4y8"     // public anon key (safe to ship; access is protected by row-level security)
    const val REDIRECT = "netssh://auth-callback"
    val configured get() = URL.isNotEmpty() && ANON_KEY.isNotEmpty()
}

@Serializable data class AuthSession(val accessToken: String, val refreshToken: String, val expiresAt: Long, val userId: String, val email: String = "")

/** Cross-platform, end-to-end encrypted vault format (identical on iOS and Android). */
@Serializable data class SyncHost(val id: String, val label: String, val hostname: String, val port: Int, val username: String, val group: String = "",
                                  val keyId: String? = null, val jumpHostId: String? = null, val password: String? = null)
@Serializable data class SyncKey(val id: String, val label: String, val type: String, val publicKey: String, val privateKey: String, val passphrase: String? = null)
@Serializable data class SyncSnippet(val id: String, val name: String, val script: String)
@Serializable data class SyncKnown(val host: String, val type: String, val fingerprint: String)
@Serializable data class SyncPayload(val v: Int = 1, val updatedAt: Long, val hosts: List<SyncHost>, val keys: List<SyncKey>, val snippets: List<SyncSnippet>,
                                     val knownHosts: List<SyncKnown>, val deleted: List<String> = emptyList())

/** A sign-in link that this phone did not ask for, so the user has to agree. [email] is null if the link does not say. */
data class SignInQuestion(val email: String?, val link: Uri)

object Account {
    val session = mutableStateOf<AuthSession?>(null)
    val status = mutableStateOf("")
    val busy = mutableStateOf(false)
    val lastSync = mutableStateOf<Long?>(null)
    /** Sign-in methods linked to this account: provider -> email shown for it. */
    val identities = mutableStateOf<Map<String, String>>(emptyMap())
    /** A sign-in link that was just opened. It waits here until the app is unlocked, then goes to [handleCallback]. */
    val link = mutableStateOf<Uri?>(null)
    val signInQuestion = mutableStateOf<SignInQuestion?>(null)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val main = Handler(Looper.getMainLooper())

    fun load() {
        session.value = Secrets.get("sync-session")?.let { runCatching { json.decodeFromString<AuthSession>(it) }.getOrNull() }
        lastSync.value = Secrets.get("sync-last")?.toLongOrNull()
    }
    private fun store(s: AuthSession?) { Secrets.set("sync-session", s?.let { json.encodeToString(AuthSession.serializer(), it) }); main.post { session.value = s } }
    val hasSyncPassword get() = !Secrets.get("sync-pass").isNullOrEmpty()
    fun setSyncPassword(p: String) = Secrets.set("sync-pass", p)

    // ---------- HTTP ----------
    private fun http(method: String, path: String, body: String? = null, token: String? = null, extra: Map<String, String> = emptyMap()): Pair<Int, String> {
        val c = URL(SyncConfig.URL + path).openConnection() as HttpURLConnection
        c.requestMethod = method; c.connectTimeout = 15000; c.readTimeout = 20000
        c.setRequestProperty("apikey", SyncConfig.ANON_KEY)
        c.setRequestProperty("Authorization", "Bearer ${token ?: SyncConfig.ANON_KEY}")
        c.setRequestProperty("Content-Type", "application/json")
        extra.forEach { (k, v) -> c.setRequestProperty(k, v) }
        if (body != null) { c.doOutput = true; c.outputStream.use { it.write(body.toByteArray()) } }
        val code = c.responseCode
        val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
        return code to text
    }
    private fun err(t: String) = runCatching { Json.parseToJsonElement(t).jsonObject.let { o -> (o["msg"] ?: o["error_description"] ?: o["message"] ?: o["error"])?.jsonPrimitive?.content } }.getOrNull() ?: t.take(200)

    private fun bg(work: () -> String) { busy.value = true; status.value = ""
        thread { val r = runCatching(work); main.post { busy.value = false; status.value = r.getOrElse { it.message ?: "Something went wrong." } } } }

    // ---------- Auth ----------
    fun sendEmailCode(email: String, done: () -> Unit) = bg {
        signInStarted(email)
        val (c, t) = http("POST", "/auth/v1/otp?redirect_to=" + Uri.encode(SyncConfig.REDIRECT), buildJsonObject { put("email", email); put("create_user", true) }.toString())
        if (c >= 400) throw Exception(err(t)); main.post(done); "Check $email and tap the sign-in link on this phone."
    }
    fun verifyEmailCode(email: String, code: String) = bg {
        val (c, t) = http("POST", "/auth/v1/verify", buildJsonObject { put("type", "email"); put("email", email); put("token", code.trim()) }.toString())
        if (c >= 400) throw Exception(err(t)); acceptTokenResponse(t); "Signed in as $email"
    }
    /** Email + password sign-in (used by the store reviewers' demo account; the email link still works without one). */
    fun signInWithPassword(email: String, password: String) = bg {
        val (c, t) = http("POST", "/auth/v1/token?grant_type=password", buildJsonObject { put("email", email); put("password", password) }.toString())
        if (c >= 400) throw Exception(err(t)); acceptTokenResponse(t); "Signed in as $email"
    }
    fun oauthUrl(provider: String): String = "${SyncConfig.URL}/auth/v1/authorize?provider=$provider&redirect_to=${Uri.encode(SyncConfig.REDIRECT)}"

    /** Notes that a sign-in was started on this phone, for [handleCallback]. [email]: where the link was sent; empty for Google. */
    fun signInStarted(email: String = "") = Secrets.set("sync-asked", "${System.currentTimeMillis()} $email")
    private fun askedHere(email: String?): Boolean {
        val (at, to) = Secrets.get("sync-asked")?.split(" ", limit = 2) ?: return false
        return System.currentTimeMillis() - at.toLong() in 0..3_600_000 && (to.isEmpty() || to.equals(email, ignoreCase = true))
    }

    /** netssh://auth-callback#access_token=…&refresh_token=…&expires_in=…
     *  Anyone can make such a link for their own account, and the next sync would then send this vault there.
     *  So it only goes through without a question if this phone asked for it within the last hour. */
    fun handleCallback(uri: Uri) {
        val token = callbackFields(uri)["access_token"] ?: return acceptCallback(uri)   // no sign-in, only the server's error message
        // Not verified, so only used to ask and compare. acceptCallback() lets the server check the token.
        val claims = runCatching { Json.parseToJsonElement(String(java.util.Base64.getUrlDecoder().decode(token.split(".")[1]))).jsonObject }.getOrNull()
        fun claim(k: String) = (claims?.get(k) as? JsonPrimitive)?.contentOrNull
        val email = claim("email")?.takeIf { e -> '@' in e && e.length < 255 && e.none { it.isWhitespace() || it.isISOControl() } }
        val current = session.value
        if (askedHere(email) && (current == null || current.userId == claim("sub"))) acceptCallback(uri) else signInQuestion.value = SignInQuestion(email, uri)
    }
    private fun callbackFields(uri: Uri) =
        (uri.fragment ?: uri.query ?: "").split("&").mapNotNull { it.split("=", limit = 2).takeIf { p -> p.size == 2 } }.associate { it[0] to Uri.decode(it[1]) }
    fun acceptCallback(uri: Uri) = bg {
        val f = callbackFields(uri)
        f["error_description"]?.let { throw Exception(it) }
        val at = f["access_token"] ?: throw Exception("Sign-in was cancelled.")
        val (c, t) = http("GET", "/auth/v1/user", token = at); if (c >= 400) throw Exception(err(t))
        val u = Json.parseToJsonElement(t).jsonObject
        setIdentities(u)
        store(AuthSession(at, f["refresh_token"] ?: "", System.currentTimeMillis() / 1000 + (f["expires_in"]?.toLongOrNull() ?: 3600),
            u["id"]!!.jsonPrimitive.content, u["email"]?.jsonPrimitive?.contentOrNull ?: ""))
        Secrets.set("sync-asked", null)
        "Signed in"
    }
    private fun acceptTokenResponse(t: String) {
        val o = Json.parseToJsonElement(t).jsonObject; val u = o["user"]!!.jsonObject
        setIdentities(u)
        store(AuthSession(o["access_token"]!!.jsonPrimitive.content, o["refresh_token"]!!.jsonPrimitive.content,
            System.currentTimeMillis() / 1000 + (o["expires_in"]?.jsonPrimitive?.long ?: 3600), u["id"]!!.jsonPrimitive.content, u["email"]?.jsonPrimitive?.contentOrNull ?: ""))
    }
    private fun token(): String {
        val s = session.value ?: throw Exception("Not signed in.")
        if (System.currentTimeMillis() / 1000 < s.expiresAt - 60) return s.accessToken
        val (c, t) = http("POST", "/auth/v1/token?grant_type=refresh_token", buildJsonObject { put("refresh_token", s.refreshToken) }.toString())
        if (c >= 400) { store(null); throw Exception("Your session expired. Please sign in again.") }
        acceptTokenResponse(t); return Json.parseToJsonElement(t).jsonObject["access_token"]!!.jsonPrimitive.content
    }
    private fun setIdentities(u: JsonObject) {
        val m = (u["identities"] as? JsonArray).orEmpty().mapNotNull { e ->
            val i = e as? JsonObject ?: return@mapNotNull null
            val p = i["provider"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            p to ((i["identity_data"] as? JsonObject)?.get("email")?.jsonPrimitive?.contentOrNull ?: "")
        }.toMap()
        main.post { identities.value = m }
    }
    fun loadIdentities() { if (session.value == null) return
        thread { runCatching { val (c, t) = http("GET", "/auth/v1/user", token = token()); if (c < 400) setIdentities(Json.parseToJsonElement(t).jsonObject) } } }
    /** Link Google to the signed-in account (manual linking). Supabase returns the Google URL; the callback brings a fresh session. */
    fun linkGoogle(open: (String) -> Unit) = bg {
        val (c, t) = http("GET", "/auth/v1/user/identities/authorize?provider=google&skip_http_redirect=true&redirect_to=" + Uri.encode(SyncConfig.REDIRECT), token = token())
        if (c >= 400) throw Exception(err(t))
        val url = Json.parseToJsonElement(t).jsonObject["url"]?.jsonPrimitive?.contentOrNull ?: throw Exception("Could not start linking.")
        signInStarted(); main.post { open(url) }; ""
    }
    fun signOut() { store(null); identities.value = emptyMap(); Secrets.set("sync-last", null); lastSync.value = null; status.value = "Signed out. Your data stays on this device." }
    fun deleteAccount() = bg {
        val (c, t) = http("POST", "/rest/v1/rpc/delete_me", "{}", token()); if (c >= 400) throw Exception(err(t))
        store(null); Secrets.set("sync-pass", null); "Your account and synced data were deleted."
    }

    // ---------- End-to-end encryption (PBKDF2-SHA256 → AES-256-GCM) ----------
    private fun keyFor(pass: String, uid: String): SecretKeySpec {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return SecretKeySpec(f.generateSecret(PBEKeySpec(pass.toCharArray(), "netssh-sync:$uid".toByteArray(), 210_000, 256)).encoded, "AES")
    }
    private fun encrypt(plain: String, pass: String, uid: String): String {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.ENCRYPT_MODE, keyFor(pass, uid), GCMParameterSpec(128, iv))
        val b = android.util.Base64.NO_WRAP
        return "v1." + android.util.Base64.encodeToString(iv, b) + "." + android.util.Base64.encodeToString(c.doFinal(plain.toByteArray()), b)
    }
    private fun decrypt(blob: String, pass: String, uid: String): String {
        val p = blob.split("."); if (p.size != 3 || p[0] != "v1") throw Exception("Unknown sync format.")
        val b = android.util.Base64.NO_WRAP
        val c = Cipher.getInstance("AES/GCM/NoPadding"); c.init(Cipher.DECRYPT_MODE, keyFor(pass, uid), GCMParameterSpec(128, android.util.Base64.decode(p[1], b)))
        return runCatching { String(c.doFinal(android.util.Base64.decode(p[2], b))) }.getOrElse { throw Exception("Wrong sync password.") }
    }

    // ---------- Payload <-> local vault ----------
    private fun localPayload(): SyncPayload {
        val s = Vault.s
        return SyncPayload(updatedAt = System.currentTimeMillis(),
            hosts = s.hosts.map { SyncHost(it.id, it.label, it.hostname, it.port, it.username, it.group, it.keyId, it.jumpHostId, Secrets.get(it.passwordAccount)) },
            keys = s.keys.mapNotNull { k -> Secrets.get(k.secretAccount)?.let { SyncKey(k.id, k.label, k.type, k.publicKey, it, Secrets.get(k.passphraseAccount)) } },
            snippets = s.snippets.map { SyncSnippet(it.id, it.name, it.script) },
            knownHosts = s.knownHosts.map { SyncKnown(it.host, it.type, it.fingerprint) },
            deleted = Vault.s.deleted)
    }
    private fun merge(r0: SyncPayload) {
        // IDs are UUIDs; iOS may send upper-case. Normalise so the same item never appears twice.
        val r = r0.copy(hosts = r0.hosts.map { it.copy(id = it.id.lowercase(), keyId = it.keyId?.lowercase(), jumpHostId = it.jumpHostId?.lowercase()) },
            keys = r0.keys.map { it.copy(id = it.id.lowercase()) }, snippets = r0.snippets.map { it.copy(id = it.id.lowercase()) }, deleted = r0.deleted.map { it.lowercase() })
        val gone = (r.deleted + Vault.s.deleted.map { it.lowercase() }).toSet()
        r.keys.filter { it.id !in gone }.forEach { Secrets.set("key-${it.id}", it.privateKey); Secrets.set("key-pp-${it.id}", it.passphrase) }
        r.hosts.filter { it.id !in gone && it.password != null && Secrets.get("host-pw-${it.id}").isNullOrEmpty() }.forEach { Secrets.set("host-pw-${it.id}", it.password) }
        val merged = java.util.concurrent.CountDownLatch(1)
        main.post {
            Vault.update { s ->
                val hosts = (s.hosts + r.hosts.filter { h -> s.hosts.none { it.id.lowercase() == h.id } }.map { Host(it.id, it.label, it.hostname, it.port, it.username, it.keyId, it.jumpHostId, it.group) }).filter { it.id.lowercase() !in gone }.distinctBy { it.id.lowercase() }
                val keys = (s.keys + r.keys.filter { k -> s.keys.none { it.id.lowercase() == k.id } }.map { SshKey(it.id, it.label, it.type, it.publicKey) }).filter { it.id.lowercase() !in gone }.distinctBy { it.id.lowercase() }
                val snippets = (s.snippets + r.snippets.filter { n -> s.snippets.none { it.id.lowercase() == n.id } }.map { Snippet(it.id, it.name, it.script) }).filter { it.id.lowercase() !in gone }.distinctBy { it.id.lowercase() }
                val known = s.knownHosts + r.knownHosts.filter { k -> s.knownHosts.none { it.host == k.host } }.map { KnownHost(it.host, it.type, it.fingerprint) }
                s.copy(hosts = hosts, keys = keys, snippets = snippets, knownHosts = known, deleted = gone.toList())
            }
            merged.countDown()
        }
        // Wait for the update: the upload re-reads the vault and would otherwise leave out what was just downloaded. Runs on a background thread (bg).
        if (!merged.await(10, java.util.concurrent.TimeUnit.SECONDS)) throw Exception("Sync could not update this device. Try again.")
    }

    fun syncNow() = bg {
        val pass = Secrets.get("sync-pass") ?: throw Exception("Set a sync password first.")
        val tk = token(); val uid = session.value!!.userId
        val (c, t) = http("GET", "/rest/v1/vaults?select=blob&user_id=eq.$uid", token = tk); if (c >= 400) throw Exception(err(t))
        val rows = Json.parseToJsonElement(t).jsonArray
        if (rows.isNotEmpty()) merge(json.decodeFromString(SyncPayload.serializer(), decrypt(rows[0].jsonObject["blob"]!!.jsonPrimitive.content, pass, uid)))
        val blob = encrypt(json.encodeToString(SyncPayload.serializer(), localPayload()), pass, uid)
        val (c2, t2) = http("POST", "/rest/v1/vaults", buildJsonObject { put("user_id", uid); put("blob", blob) }.toString(), tk,
            mapOf("Prefer" to "resolution=merge-duplicates,return=minimal"))
        if (c2 >= 400) throw Exception(err(t2))
        val now = System.currentTimeMillis(); Secrets.set("sync-last", now.toString()); main.post { lastSync.value = now }
        "Synced ✓ ${Vault.s.hosts.size} hosts, ${Vault.s.keys.size} keys, ${Vault.s.snippets.size} snippets"
    }
}
