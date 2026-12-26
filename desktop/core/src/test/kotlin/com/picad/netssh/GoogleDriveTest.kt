package com.picad.netssh

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Google's sign-in and Drive's app folder, on this computer, for the tests. */
class FakeGoogle : AutoCloseable {
    class F(val name: String, var text: String, val created: String)
    val files = java.util.concurrent.ConcurrentSkipListMap<String, F>()
    val calls = java.util.Collections.synchronizedList(ArrayList<String>())
    @Volatile var revoked = false; @Volatile var scope = GoogleDrive.SCOPE; @Volatile var listAnswer: String? = null; @Volatile var pageSize = 1000
    @Volatile var access = "at-0"; @Volatile var tokenGate: CountDownLatch? = null
    @Volatile private var challenge = ""; @Volatile private var redirect = ""; private var n = 0
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    private val base = "http://127.0.0.1:${server.address.port}"
    val config = GoogleDrive.Config("test-client", "test-secret", "$base/auth", "$base/token", "$base/files", "$base/upload")
    private val http = HttpClient.newHttpClient()
    init { server.createContext("/") { x -> x.use { runCatching { handle(it) }.onFailure { e -> answer(x, 500, e.toString()) } } }; server.start() }
    override fun close() = server.stop(0)

    fun add(name: String, text: String, created: String = "%05d".format(n)) = "id${n++}".also { files[it] = F(name, text, created) }
    fun text(name: String) = files.values.single { it.name == name }.text

    private fun answer(x: HttpExchange, code: Int, text: String) { val b = text.toByteArray(); x.sendResponseHeaders(code, if (b.isEmpty()) -1 else b.size.toLong()); if (b.isNotEmpty()) x.responseBody.write(b) }
    private fun handle(x: HttpExchange) {
        val path = x.requestURI.path; val q = parse(x.requestURI.rawQuery); val body = String(x.requestBody.readBytes()); calls += "${x.requestMethod} $path"
        if (path == "/token") {
            tokenGate?.await(5, TimeUnit.SECONDS)
            val f = parse(body); check(f["client_id"] == "test-client" && f["client_secret"] == "test-secret")
            val ok = if (f["grant_type"] == "refresh_token") !revoked && f["refresh_token"] == "rt" else
                f["code"] == "good" && f["redirect_uri"] == redirect && Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(f["code_verifier"]!!.toByteArray())) == challenge
            if (!ok) return answer(x, 400, """{"error":"invalid_grant","error_description":"Token has been expired or revoked."}""")
            access = "at-${n++}"
            return answer(x, 200, """{"access_token":"$access","expires_in":3599,"scope":"$scope"${if (f["grant_type"] == "refresh_token") "" else ",\"refresh_token\":\"rt\""}}""")
        }
        if (x.requestHeaders.getFirst("Authorization") != "Bearer $access") return answer(x, 401, """{"error":{"message":"Invalid Credentials"}}""")
        val id = path.substringAfterLast("/"); val f = files[id]
        when {
            path == "/files" -> {
                check(q["spaces"] == "appDataFolder"); listAnswer?.let { return answer(x, 200, it) }
                val from = q["pageToken"]?.toInt() ?: 0; val all = files.entries.toList(); val part = all.drop(from).take(pageSize)
                answer(x, 200, buildJsonObject {
                    if (from + pageSize < all.size) put("nextPageToken", "${from + pageSize}")
                    putJsonArray("files") { part.forEach { (i, f) -> addJsonObject { put("id", i); put("name", f.name); put("createdTime", f.created) } } }
                }.toString())
            }
            x.requestMethod == "POST" -> {
                val parts = body.split("--" + x.requestHeaders.getFirst("Content-Type").substringAfter("boundary=")).map { it.substringAfter("\r\n\r\n").removeSuffix("\r\n") }
                val meta = Json.parseToJsonElement(parts[1]).jsonObject; check(meta["parents"]!!.jsonArray.single().jsonPrimitive.content == "appDataFolder")
                answer(x, 200, """{"id":"${add(meta["name"]!!.jsonPrimitive.content, parts[2])}"}""")
            }
            f == null -> answer(x, 404, """{"error":{"message":"File not found"}}""")
            x.requestMethod == "PATCH" -> { check(q["uploadType"] == "media"); f.text = body; answer(x, 200, "{}") }
            x.requestMethod == "DELETE" -> { files.remove(id); answer(x, 204, "") }
            else -> { check(q["alt"] == "media"); answer(x, 200, f.text) }
        }
    }
    fun get(url: String): HttpResponse<String> = http.send(HttpRequest.newBuilder(URI(url)).build(), HttpResponse.BodyHandlers.ofString())

    /** The user's browser: allows access and follows the redirect. */
    fun allow(url: String) { val q = opened(url); assertEquals(200, get("$redirect/?state=${q["state"]}&code=good").statusCode()) }
    /** Checks what the app asked for, as Google would. */
    fun opened(url: String): Map<String, String> {
        val q = parse(URI(url).rawQuery); challenge = q["code_challenge"]!!; redirect = q["redirect_uri"]!!
        assertEquals(listOf("test-client", "code", GoogleDrive.SCOPE, "S256", "offline"), listOf("client_id", "response_type", "scope", "code_challenge_method", "access_type").map { q[it] })
        assertTrue(redirect.matches(Regex("http://127\\.0\\.0\\.1:\\d+"))); assertTrue(q["state"]!!.length >= 32)
        return q
    }
    private fun parse(q: String?) = q.orEmpty().split("&").filter { "=" in it }.associate { it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), "UTF-8") }
}

class GoogleDriveTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var g: FakeGoogle
    @Before fun start() { g = FakeGoogle(); GoogleDrive.config = g.config; Secrets.onChange = null; Secrets.init(tmp.root, protectorFor(tmp.root)); GoogleDrive.disconnect() }
    @After fun stop() { GoogleDrive.disconnect(); GoogleDrive.config = null; g.close() }

    @Test fun notConfiguredWithoutAClient() {
        assertNull(GoogleDrive.load(null)); assertNull(GoogleDrive.load("client_id=\nclient_secret=x")); assertEquals("a", GoogleDrive.load("client_id = a\nclient_secret=b")!!.clientId)
        GoogleDrive.config = null
        assertFalse(GoogleDrive.configured || GoogleDrive.connected); assertNotNull(GoogleDrive.connect({ fail("no browser") }))
    }

    @Test fun signsInAndKeepsTheRefreshToken() {
        assertNull(GoogleDrive.connect(g::allow)); assertTrue(GoogleDrive.connected)
        assertEquals("rt", Secrets.get("google-refresh-token")); assertEquals(g.access, GoogleDrive.accessToken())
        assertEquals("the token is reused", 1, g.calls.count { it == "POST /token" })
        assertNotEquals("a refused token is replaced", GoogleDrive.accessToken(g.access), "at-0")
        GoogleDrive.disconnect(); assertFalse(GoogleDrive.connected)
        assertTrue(runCatching { GoogleDrive.accessToken() }.exceptionOrNull() is GoogleDrive.NeedsConnect)
    }

    @Test fun wrongStateIsRefused() {
        assertNull(GoogleDrive.connect({ url ->
            val q = g.opened(url); val r = q["redirect_uri"]
            for (bad in listOf("/?state=evil&code=evil", "/?code=evil", "/?state=evil&error=access_denied", "/favicon.ico")) assertEquals(400, g.get(r + bad).statusCode())
            assertFalse(GoogleDrive.connected)
            val page = g.get("$r/?state=${q["state"]}&code=good"); assertEquals(200, page.statusCode()); assertTrue("close this tab" in page.body())
        }))
        assertTrue(GoogleDrive.connected)
    }

    @Test fun refusedTimedOutOrCancelled() {
        fun failed(want: String, got: String?) { assertTrue("$got", got!!.contains(want)); assertFalse(GoogleDrive.connected) }
        failed("wasn't allowed", GoogleDrive.connect({ val q = g.opened(it); g.get("${q["redirect_uri"]}/?state=${q["state"]}&error=access_denied") }))
        failed("too long", GoogleDrive.connect({}, timeoutMs = 50))
        failed("cancelled", GoogleDrive.connect({ GoogleDrive.cancel() }))
        failed("invalid_grant", GoogleDrive.connect({ val q = g.opened(it); g.get("${q["redirect_uri"]}/?state=${q["state"]}&code=bad") }))
        g.scope = "openid"; failed("wasn't allowed", GoogleDrive.connect(g::allow)); g.scope = GoogleDrive.SCOPE
        failed("no browser", GoogleDrive.connect({ error("no browser") }))
        // Cancelled while Google is answering: the sign-in must not come through after all.
        val gate = CountDownLatch(1); g.tokenGate = gate
        failed("cancelled", GoogleDrive.connect({ g.allow(it); thread { while ("POST /token" !in g.calls.drop(1)) Thread.sleep(2); GoogleDrive.cancel(); gate.countDown() } }))
    }

    @Test fun revokedMeansConnectAgain() {
        GoogleDrive.connect(g::allow); g.revoked = true; g.access = "other"
        assertTrue(runCatching { DriveStore().list() }.exceptionOrNull() is GoogleDrive.NeedsConnect); assertFalse(GoogleDrive.connected)
    }

    @Test fun driveFiles() {
        GoogleDrive.connect(g::allow); val s = DriveStore()
        assertEquals(emptyList<String>(), s.list()); assertNull(s.read("a"))
        s.write("a", "one é\r\n"); s.write("b", "x"); assertEquals("one é\r\n", s.read("a")); s.write("a", "two"); assertEquals("two", g.text("a"))
        g.pageSize = 1; assertEquals(setOf("a", "b"), DriveStore().list().toSet())
        g.access = "expired on Google's side"; assertEquals("two", s.read("a"))                // 401, new token, again
        val old = g.files.entries.first { it.value.name == "a" }.key
        g.files.remove(old); g.add("a", "three"); assertEquals("file replaced", "three", s.read("a"))
        g.files.entries.removeIf { it.value.name == "a" }; s.write("a", "four"); assertEquals("written again after it vanished", "four", g.text("a"))
        s.delete("a"); s.delete("a"); assertNull(s.read("a")); assertEquals("x", s.read("b"))
    }

    @Test fun twoFilesWithOneNameTakesTheOldest() {
        GoogleDrive.connect(g::allow); g.add("vault.json", "newer", "2026-02-02"); g.add("vault.json", "older", "2026-01-01"); g.add("vault.json", "newest", "2026-03-03")
        assertEquals("older", DriveStore().read("vault.json"))
    }

    @Test fun strangeListIsNotAnEmptyDrive() {
        GoogleDrive.connect(g::allow)
        for (odd in listOf("{}", "<html>", "[]")) { g.listAnswer = odd; assertTrue(runCatching { DriveStore().list() }.isFailure) }
        g.close(); assertTrue(runCatching { DriveStore().list() }.exceptionOrNull()!!.message!!.contains("internet"))
        assertTrue("being offline doesn't sign out", GoogleDrive.connected)
    }
}
