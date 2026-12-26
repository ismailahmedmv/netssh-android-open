package com.picad.netssh

// Sync v2 on desktop: the vault lives in the user's own Google Drive, in the hidden app folder (drive.appdata).
// Sign-in happens in the normal browser (OAuth for desktop apps: loopback redirect + PKCE). The build adds
// google-oauth.properties with client_id and client_secret; without it Google Drive is simply not offered.

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.*
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.Properties
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

object GoogleDrive {
    const val SCOPE = "https://www.googleapis.com/auth/drive.appdata"
    private const val REFRESH = "google-refresh-token"

    /** The OAuth client and Google's addresses (tests point them at a local server). */
    class Config(val clientId: String, val clientSecret: String,
        val authUrl: String = "https://accounts.google.com/o/oauth2/v2/auth", val tokenUrl: String = "https://oauth2.googleapis.com/token",
        val filesUrl: String = "https://www.googleapis.com/drive/v3/files", val uploadUrl: String = "https://www.googleapis.com/upload/drive/v3/files")

    /** Google no longer accepts the saved sign-in: the user has to connect again. */
    class NeedsConnect : IOException("Google Drive needs you to connect again.")

    internal fun load(text: String?): Config? {
        val p = Properties().apply { load((text ?: return null).reader()) }
        val id = p.getProperty("client_id").orEmpty().trim(); val secret = p.getProperty("client_secret").orEmpty().trim()
        return if (id.isEmpty() || secret.isEmpty()) null else Config(id, secret)
    }
    @Volatile internal var config: Config? = load(GoogleDrive::class.java.getResourceAsStream("/google-oauth.properties")?.use { String(it.readBytes()) })

    private val http: HttpClient by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build() }
    @Volatile private var token: Pair<String, Long>? = null      // access token, and when to renew it
    @Volatile private var attempt: CompletableFuture<String>? = null

    /** False when this build has no Google client: show "not available" and don't offer to connect. */
    val configured get() = config != null
    val connected get() = configured && Secrets.get(REFRESH) != null

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun form(vararg p: Pair<String, String>) = p.joinToString("&") { (k, v) -> "$k=${enc(v)}" }
    private fun random(n: Int) = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(n).also { SecureRandom().nextBytes(it) })

    /** Signs in through the browser. Blocks until done, so not on the UI thread. Returns null, or what went wrong. */
    fun connect(openBrowser: (String) -> Unit = ::browse, timeoutMs: Long = 300_000): String? {
        val cfg = config ?: return "Google Drive isn't available in this version."
        val code = CompletableFuture<String>(); attempt?.cancel(true); attempt = code
        var server: HttpServer? = null
        return try {
            server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
            val verifier = random(48); val state = random(24); val redirect = "http://127.0.0.1:${server.address.port}"
            server.createContext("/") { x ->
                val q = x.requestURI.rawQuery.orEmpty().split("&").filter { "=" in it }
                    .associate { it.substringBefore("=") to runCatching { URLDecoder.decode(it.substringAfter("="), "UTF-8") }.getOrDefault("") }
                // Anything without our state isn't the answer to this sign-in: refuse it and keep waiting.
                val ours = x.requestURI.path == "/" && MessageDigest.isEqual(q["state"].orEmpty().toByteArray(), state.toByteArray())
                val page = "<!doctype html><meta charset=utf-8><title>NET SSH</title><body style=\"font-family:sans-serif;text-align:center;margin-top:20vh\">" +
                    if (ours) "<h2>NET SSH</h2><p>You can close this tab and go back to NET SSH." else "<p>This page is only for signing in to NET SSH."
                x.responseHeaders.add("Content-Type", "text/html; charset=utf-8"); x.responseHeaders.add("Cache-Control", "no-store")
                x.use { val b = page.toByteArray(); it.sendResponseHeaders(if (ours) 200 else 400, b.size.toLong()); it.responseBody.write(b) }
                if (ours) q["code"]?.let(code::complete) ?: code.completeExceptionally(IOException(
                    if (q["error"] == "access_denied") "Google Drive access wasn't allowed." else "Google sign-in failed (${q["error"] ?: "no answer"})."))
            }
            server.start()
            val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
            openBrowser(cfg.authUrl + "?" + form("client_id" to cfg.clientId, "redirect_uri" to redirect, "response_type" to "code", "scope" to SCOPE,
                "code_challenge" to challenge, "code_challenge_method" to "S256", "state" to state, "access_type" to "offline", "prompt" to "consent"))
            val got = code.get(timeoutMs, TimeUnit.MILLISECONDS)
            val (status, r) = token(cfg, "grant_type" to "authorization_code", "code" to got, "code_verifier" to verifier, "redirect_uri" to redirect)
            if (code !== attempt) throw CancellationException()     // cancelled while Google answered
            val refresh = r.str("refresh_token"); val access = r.str("access_token")
            when {
                status != 200 || access == null || refresh == null -> "Google sign-in failed (${r.str("error") ?: status})."
                r.str("scope")?.split(" ")?.contains(SCOPE) == false -> "Google Drive access wasn't allowed."   // the box was left unticked
                else -> { Secrets.set(REFRESH, refresh); keep(access, r); null }
            }
        } catch (e: CancellationException) { "Google sign-in was cancelled." }
        catch (e: TimeoutException) { "Google sign-in took too long. Try again." }
        catch (e: ExecutionException) { e.cause?.message ?: "Google sign-in failed." }
        catch (e: Exception) { e.message ?: "Google sign-in failed." }
        finally { server?.stop(0); if (attempt === code) attempt = null }
    }

    /** Stops a sign-in that is waiting for the browser. */
    fun cancel() { val a = attempt; attempt = null; a?.cancel(true) }

    /** Forgets the sign-in on this computer. Not revoked at Google: that could also disconnect the user's other devices. */
    fun disconnect() { cancel(); token = null; Secrets.set(REFRESH, null) }

    private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.contentOrNull
    private fun keep(access: String, r: JsonObject) { token = access to System.currentTimeMillis() + ((r.str("expires_in")?.toLongOrNull() ?: 3600) - 60) * 1000 }

    private fun token(cfg: Config, vararg p: Pair<String, String>): Pair<Int, JsonObject> {
        val r = send(HttpRequest.newBuilder(URI(cfg.tokenUrl)).header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form("client_id" to cfg.clientId, "client_secret" to cfg.clientSecret, *p))))
        return r.statusCode() to (runCatching { Json.parseToJsonElement(String(r.body())).jsonObject }.getOrNull() ?: JsonObject(emptyMap()))
    }

    internal fun send(b: HttpRequest.Builder): HttpResponse<ByteArray> =
        try { http.send(b.timeout(Duration.ofSeconds(60)).build(), HttpResponse.BodyHandlers.ofByteArray()) }
        catch (e: IOException) { throw IOException("Can't reach Google Drive. Check the internet connection.", e) }

    /** An access token that works now; [rejected] is one that Drive just refused. Network call, so not on the UI thread. */
    @Synchronized fun accessToken(rejected: String? = null): String {
        val cfg = config ?: throw NeedsConnect(); val refresh = Secrets.get(REFRESH) ?: throw NeedsConnect()
        token?.let { (t, until) -> if (t != rejected && System.currentTimeMillis() < until) return t }
        val (status, r) = token(cfg, "grant_type" to "refresh_token", "refresh_token" to refresh)
        val current = Secrets.get(REFRESH) == refresh       // false: disconnected or connected again meanwhile
        if (r.str("error") == "invalid_grant") { if (current) { token = null; Secrets.set(REFRESH, null) }; throw NeedsConnect() }
        val access = r.str("access_token")
        if (status != 200 || access == null) throw IOException("Google sign-in failed (${r.str("error") ?: status}).")
        if (!current) throw NeedsConnect()
        r.str("refresh_token")?.let { Secrets.set(REFRESH, it) }
        keep(access, r); return access
    }

    private fun browse(url: String) {
        val d = if (java.awt.Desktop.isDesktopSupported()) java.awt.Desktop.getDesktop() else null
        if (d != null && d.isSupported(java.awt.Desktop.Action.BROWSE)) d.browse(URI(url))
        else if (AppDirs.isWindows) ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url).start()
        else throw IOException("Couldn't open the browser.")
    }
}

/** Files in Drive's appDataFolder: only NET SSH can see them, and NET SSH can't see anything else. */
class DriveStore : SyncStore {
    private val cfg = GoogleDrive.config ?: throw GoogleDrive.NeedsConnect()
    private val ids = HashMap<String, String>()

    /** Null when the file isn't there (404). */
    private fun call(method: String, url: String, body: ByteArray? = null, type: String? = null, rejected: String? = null): ByteArray? {
        val tk = GoogleDrive.accessToken(rejected)
        val b = HttpRequest.newBuilder(URI(url)).header("Authorization", "Bearer $tk")
            .method(method, body?.let(HttpRequest.BodyPublishers::ofByteArray) ?: HttpRequest.BodyPublishers.noBody())
        if (type != null) b.header("Content-Type", type)
        val r = GoogleDrive.send(b)
        if (r.statusCode() == 401 && rejected == null) return call(method, url, body, type, tk)
        if (r.statusCode() == 404) return null
        if (r.statusCode() !in 200..299) {
            val msg = runCatching { Json.parseToJsonElement(String(r.body())).jsonObject["error"]!!.jsonObject["message"]!!.jsonPrimitive.content }.getOrNull()
            throw IOException(msg ?: "Google Drive error ${r.statusCode()}")
        }
        return r.body()
    }

    override fun list(): List<String> {
        val found = HashMap<String, Pair<String, String>>(); var page: String? = null      // name -> created, id
        do {
            val u = "${cfg.filesUrl}?spaces=appDataFolder&pageSize=1000&fields=" + URLEncoder.encode("nextPageToken,files(id,name,createdTime)", "UTF-8") +
                (page?.let { "&pageToken=" + URLEncoder.encode(it, "UTF-8") } ?: "")
            // Never take a strange answer for an empty Drive: that would start a second vault.
            val o = call("GET", u)?.let { b -> runCatching { Json.parseToJsonElement(String(b)).jsonObject }.getOrNull() }
            val files = o?.get("files") as? JsonArray ?: throw IOException("Google Drive gave an unexpected answer. Try again later.")
            for (f in files.map { it.jsonObject }) {
                val name = f["name"]!!.jsonPrimitive.content; val it = (f["createdTime"]?.jsonPrimitive?.contentOrNull ?: "") to f["id"]!!.jsonPrimitive.content
                // Drive allows two files with one name (two devices creating at the same moment): always use the oldest.
                val had = found[name]; if (had == null || it.first < had.first) found[name] = it
            }
            page = o["nextPageToken"]?.jsonPrimitive?.contentOrNull
        } while (page != null)
        ids.clear(); found.forEach { (name, f) -> ids[name] = f.second }
        return found.keys.toList()
    }

    private fun id(name: String): String? = ids[name] ?: run { list(); ids[name] }

    override fun read(name: String): String? {
        val cached = ids[name]
        cached?.let { c -> call("GET", "${cfg.filesUrl}/$c?alt=media")?.let { return String(it) } }
        list()                                              // not seen yet, or replaced by another file since
        val id = ids[name]?.takeIf { it != cached } ?: return null
        return call("GET", "${cfg.filesUrl}/$id?alt=media")?.let { String(it) }
    }

    override fun write(name: String, text: String) {
        id(name)?.let { if (call("PATCH", "${cfg.uploadUrl}/$it?uploadType=media", text.toByteArray(), "text/plain") != null) return; ids.remove(name) }
        val b = "netssh-" + java.util.UUID.randomUUID()
        val meta = buildJsonObject { put("name", name); putJsonArray("parents") { add("appDataFolder") } }.toString()
        val body = "--$b\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$meta\r\n--$b\r\nContent-Type: text/plain\r\n\r\n$text\r\n--$b--\r\n"
        val r = call("POST", "${cfg.uploadUrl}?uploadType=multipart&fields=id", body.toByteArray(), "multipart/related; boundary=$b")
            ?: throw IOException("Google Drive didn't save the vault.")
        runCatching { ids[name] = Json.parseToJsonElement(String(r)).jsonObject["id"]!!.jsonPrimitive.content }
    }

    override fun delete(name: String) { val id = id(name) ?: return; call("DELETE", "${cfg.filesUrl}/$id"); ids.remove(name) }
}
