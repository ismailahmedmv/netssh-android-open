package com.picad.netssh

// Sync v2 on Android: the vault lives in the user's own Google Drive, in the hidden app folder (drive.appdata).
// Google sign-in uses Play services' AuthorizationClient. The Android OAuth client in the "net-ssh" Google Cloud
// project is matched by package name + signing certificate, so no client id appears here.

import android.app.Activity
import android.content.Context
import android.content.IntentSender
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.mutableStateOf
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

object GoogleDrive {
    const val SCOPE = "https://www.googleapis.com/auth/drive.appdata"
    private val request get() = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE))).build()
    @Volatile private var token: String? = null

    fun connected(ctx: Context) = ctx.getSharedPreferences("sync", Context.MODE_PRIVATE).getBoolean("gdrive", false)
    private fun setConnected(ctx: Context, v: Boolean) = ctx.getSharedPreferences("sync", Context.MODE_PRIVATE).edit().putBoolean("gdrive", v).apply()

    /** Starts sign-in. Returns an IntentSender to launch when Google needs to ask the user, or null if already allowed. */
    fun connect(activity: Activity, done: (String?) -> Unit, needsUi: (IntentSender) -> Unit) {
        Identity.getAuthorizationClient(activity).authorize(request)
            .addOnSuccessListener { r -> if (r.hasResolution()) needsUi(r.pendingIntent!!.intentSender) else { accept(activity, r); done(null) } }
            .addOnFailureListener { done(it.localizedMessage ?: "Google sign-in failed.") }
    }

    /** Call with the result of the IntentSender launched from [connect]. */
    fun finish(ctx: Context, data: android.content.Intent?): String? = runCatching {
        accept(ctx, Identity.getAuthorizationClient(ctx).getAuthorizationResultFromIntent(data)); null
    }.getOrElse { it.localizedMessage ?: "Google Drive access wasn't allowed." }

    private fun accept(ctx: Context, r: AuthorizationResult) { token = r.accessToken; setConnected(ctx, token != null) }

    fun disconnect(ctx: Context) { token = null; setConnected(ctx, false) }

    /** A fresh access token, on a background thread. Play services refreshes it without UI once access was granted. */
    fun accessToken(ctx: Context): String {
        val r = Tasks.await(Identity.getAuthorizationClient(ctx).authorize(request))
        if (r.hasResolution()) { setConnected(ctx, false); throw Exception("Google Drive needs you to connect again.") }
        return r.accessToken ?: throw Exception("Google Drive didn't return access.")
    }
}

/** Files in Drive's appDataFolder: only NET SSH can see them, and NET SSH can't see anything else. */
class DriveStore(private val ctx: Context) : SyncStore {
    private val api = "https://www.googleapis.com/drive/v3/files"
    private val upload = "https://www.googleapis.com/upload/drive/v3/files"
    private val ids = HashMap<String, String>()
    private var tk: String? = null

    private fun call(method: String, url: String, body: ByteArray? = null, type: String? = null, retry: Boolean = true): Pair<Int, ByteArray> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = if (method == "PATCH") "POST" else method
        if (method == "PATCH") c.setRequestProperty("X-HTTP-Method-Override", "PATCH")
        c.connectTimeout = 20_000; c.readTimeout = 30_000
        c.setRequestProperty("Authorization", "Bearer ${tk ?: GoogleDrive.accessToken(ctx).also { tk = it }}")
        if (type != null) c.setRequestProperty("Content-Type", type)
        if (body != null) { c.doOutput = true; c.outputStream.use { it.write(body) } }
        val code = c.responseCode
        val bytes = (if (code >= 400) c.errorStream else c.inputStream)?.use { it.readBytes() } ?: ByteArray(0)
        if (code == 401 && retry) { tk = null; return call(method, url, body, type, false) }
        if (code >= 400 && code != 404) {
            val msg = runCatching { Json.parseToJsonElement(String(bytes)).jsonObject["error"]!!.jsonObject["message"]!!.jsonPrimitive.content }.getOrNull()
            throw Exception(msg ?: "Google Drive error $code")
        }
        return code to bytes
    }

    override fun list(): List<String> {
        val found = HashMap<String, String>(); var page: String? = null
        do {
            var u = "$api?spaces=appDataFolder&pageSize=1000&fields=nextPageToken,files(id,name)"
            if (page != null) u += "&pageToken=" + URLEncoder.encode(page, "UTF-8")
            val o = Json.parseToJsonElement(String(call("GET", u).second)).jsonObject
            o["files"]?.jsonArray?.forEach { f -> val n = f.jsonObject["name"]!!.jsonPrimitive.content; if (n !in found) found[n] = f.jsonObject["id"]!!.jsonPrimitive.content }
            page = o["nextPageToken"]?.jsonPrimitive?.contentOrNull
        } while (page != null)
        ids.clear(); ids.putAll(found)
        return found.keys.toList()
    }

    private fun id(name: String): String? = ids[name] ?: run { list(); ids[name] }

    override fun read(name: String): String? {
        val id = id(name) ?: return null
        val (code, b) = call("GET", "$api/$id?alt=media")
        if (code == 404) { ids.remove(name); return null }
        return String(b)
    }

    override fun write(name: String, text: String) {
        id(name)?.let { call("PATCH", "$upload/$it?uploadType=media", text.toByteArray(), "text/plain"); return }
        val b = "netssh-" + java.util.UUID.randomUUID()
        val meta = buildJsonObject { put("name", name); put("parents", JsonArray(listOf(JsonPrimitive("appDataFolder")))) }.toString()
        val body = "--$b\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$meta\r\n--$b\r\nContent-Type: text/plain\r\n\r\n$text\r\n--$b--\r\n"
        val (_, r) = call("POST", "$upload?uploadType=multipart&fields=id", body.toByteArray(), "multipart/related; boundary=$b")
        runCatching { ids[name] = Json.parseToJsonElement(String(r)).jsonObject["id"]!!.jsonPrimitive.content }
    }

    override fun delete(name: String) { val id = id(name) ?: return; call("DELETE", "$api/$id"); ids.remove(name) }
}

/** Provider choice, the sync key, automatic sync and the state the Sync screen shows. */
object SyncCenter {
    enum class Need { NONE, CREATE, ENTER }
    private lateinit var app: Context
    private val prefs get() = app.getSharedPreferences("sync", Context.MODE_PRIVATE)
    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var engine: SyncEngine? = null
    @Volatile private var applying = false
    private val kickRunnable = Runnable { syncNow() }
    private val tick = object : Runnable { override fun run() { kick(); main.postDelayed(this, 300_000) } }

    val provider = mutableStateOf("off")          // "off" or "gdrive" (iCloud is Apple-only)
    val auto = mutableStateOf(true)
    val busy = mutableStateOf(false)
    val status = mutableStateOf("")
    val need = mutableStateOf(Need.NONE)
    val lastSync = mutableStateOf<Long?>(null)
    val googleConnected = mutableStateOf(false)
    /** (deletions, total) when a sync stopped to ask before deleting most of the vault. Automatic sync waits meanwhile. */
    val confirmDelete = mutableStateOf<Pair<Int, Int>?>(null)

    fun init(ctx: Context) {
        app = ctx.applicationContext
        provider.value = prefs.getString("provider", "off")!!
        auto.value = prefs.getBoolean("auto", true)
        lastSync.value = prefs.getLong("last-gdrive", 0).takeIf { it > 0 }
        googleConnected.value = GoogleDrive.connected(app)
        checkForLoss()
        Vault.onChange = { if (!applying && !busy.value) kick(3_000) }
    }

    private val ledgerFile get() = java.io.File(app.filesDir, "sync-ledger-gdrive.nsv")

    /**
     * If this device has synced before (it has a ledger) but its vault or secrets are gone, the next merge would take
     * every missing item for a deletion and delete it on all devices. Note that here, at start, before anything can
     * overwrite vault.json. The flags stay set, across restarts, until a sync after the restore succeeds.
     */
    private fun checkForLoss() {
        if (!ledgerFile.exists()) return
        val s = Vault.s
        val empty = s.hosts.isEmpty() && s.keys.isEmpty() && s.snippets.isEmpty() && s.forwards.isEmpty() && s.knownHosts.isEmpty()
        val vf = java.io.File(app.filesDir, "vault.json")
        // Unreadable: not JSON, or it lists items but the app loaded none.
        val unreadable = vf.exists() && runCatching {
            val o = Json.parseToJsonElement(vf.readText()).jsonObject
            listOf("hosts", "keys", "snippets", "forwards", "knownHosts").any { (o[it] as? JsonArray)?.isNotEmpty() == true }
        }.getOrDefault(true)
        val vaultLost = empty && (!vf.exists() || unreadable)
        val secretsLost = !java.io.File(app.filesDir.parentFile, "shared_prefs/secrets.xml").exists()
        val e = prefs.edit()
        if (vaultLost) e.putBoolean("recover-vault", true)
        if (secretsLost) e.putBoolean("recover-secrets", true)
        e.apply()
    }

    /**
     * Before each merge: after a loss, put back from the ledger the items this device no longer has. Secrets that are
     * stored but can't be decrypted are always put back. Without this, sync would delete the lost items everywhere.
     */
    private fun restore(k: ByteArray) {
        val ledger = engine().ledger(k)
        if (!prefs.getBoolean("all-forwards", false)) {   // once
            GuardedAdapter.apply(AndroidVaultAdapter.hiddenForwards(ledger, AndroidVaultAdapter.snapshot().second))
            prefs.edit().putBoolean("all-forwards", true).apply()
        }
        if (ledger.isEmpty()) return
        if (prefs.getBoolean("recover-vault", false)) {
            val lost = SyncMerge.lost(ledger, AndroidVaultAdapter.snapshot().second, AndroidVaultAdapter::understands)
            GuardedAdapter.apply(lost)
            restoredCount = lost.count { it.kind != "settings" }
        }
        val secretsLost = prefs.getBoolean("recover-secrets", false)
        val s = Vault.s
        fun fix(account: String, value: String?) {
            if (value != null && (Secrets.unreadable(account) || secretsLost && Secrets.get(account) == null)) Secrets.set(account, value)
        }
        fun JsonObject.str(n: String) = (this[n] as? JsonPrimitive)?.contentOrNull
        for (r in ledger) {
            val d = r.data?.takeIf { !r.deleted } ?: continue
            when (r.kind) {
                "host" -> s.hosts.firstOrNull { it.id.lowercase() == r.id }?.let { fix(it.passwordAccount, d.str("password")) }
                "identity" -> s.identities.firstOrNull { it.id.lowercase() == r.id }?.let { fix(it.passwordAccount, d.str("password")) }
                "key" -> s.keys.firstOrNull { it.id.lowercase() == r.id }?.let { fix(it.secretAccount, d.str("privateKey")); fix(it.passphraseAccount, d.str("passphrase")) }
            }
        }
    }
    private fun recovered() {
        if (prefs.getBoolean("recover-vault", false) || prefs.getBoolean("recover-secrets", false))
            prefs.edit().remove("recover-vault").remove("recover-secrets").apply()
    }

    private var key: ByteArray?
        get() = Secrets.get("sync-key-v2-gdrive")?.let { SyncCrypto.unb64(it) }
        set(v) = Secrets.set("sync-key-v2-gdrive", v?.let { SyncCrypto.b64(it) })

    val ready get() = provider.value == "gdrive" && googleConnected.value

    fun setProvider(p: String) { provider.value = p; confirmDelete.value = null; prefs.edit().putString("provider", p).apply(); status.value = ""; need.value = Need.NONE; if (ready) syncNow() }
    fun setAuto(v: Boolean) { auto.value = v; prefs.edit().putBoolean("auto", v).apply() }
    fun googleChanged() { googleConnected.value = GoogleDrive.connected(app); if (ready) syncNow() }
    fun disconnectGoogle() { GoogleDrive.disconnect(app); confirmDelete.value = null; googleConnected.value = false; engine = null; status.value = "Google Drive disconnected. Your data stays on this device." }
    fun forgetKey() { key = null; confirmDelete.value = null; need.value = Need.ENTER; status.value = "Sync password removed from this device." }

    private fun engine(): SyncEngine = engine ?: SyncEngine(DriveStore(app), SyncV2Android.deviceId(app), android.os.Build.MODEL ?: "Android", "android",
        GuardedAdapter, ledgerIO()).also { engine = it }

    private fun ledgerIO() = object : LedgerIO {
        val f = java.io.File(app.filesDir, "sync-ledger-gdrive.nsv")
        override fun load() = f.takeIf { it.exists() }?.readText()
        override fun save(text: String) { val t = java.io.File(f.parentFile, "sync-ledger.tmp"); t.writeText(text); t.renameTo(f) }
    }

    private object GuardedAdapter : VaultAdapter by AndroidVaultAdapter {
        override fun apply(records: List<Rec>) { applying = true; try { AndroidVaultAdapter.apply(records) } finally { main.post { applying = false } } }
    }

    private fun bg(work: () -> Unit) {
        if (busy.value) return
        busy.value = true
        exec.execute { try { work() } catch (e: Exception) { main.post { status.value = e.message ?: "Sync failed." } } finally { main.post { busy.value = false } } }
    }

    fun submitPassword(pw: String) = bg {
        val k = engine().unlock(pw)
        if (k == null) { main.post { status.value = "That's not the sync password for this vault." }; return@bg }
        key = k; main.post { need.value = Need.NONE }
        runSync()
    }

    fun syncNow() { if (ready) bg { runSync() } }
    /** The user agreed to the deletions. */
    fun confirmDeletes() { confirmDelete.value = null; if (ready) bg { runSync(allowMassDelete = true) } }
    /** The user wants to keep the items: put them back on this device from the ledger, then sync. */
    fun keepVault() {
        confirmDelete.value = null
        prefs.edit().putBoolean("recover-vault", true).apply()
        if (ready) bg { runSync() }
    }
    @Volatile private var restoredCount = 0

    private fun runSync(allowMassDelete: Boolean = false) {
        try {
            val k = key
            restoredCount = 0
            if (k != null) restore(k)                                   // before the merge, or lost data counts as deleted
            val r = engine().sync(k, allowMassDelete)
            recovered()
            val restored = restoredCount
            main.post { confirmDelete.value = null }
            val now = System.currentTimeMillis(); prefs.edit().putLong("last-gdrive", now).apply()
            main.post {
                lastSync.value = now; need.value = Need.NONE
                status.value = if (restored > 0) "$restored item${if (restored == 1) "" else "s"} put back on this device. Nothing was deleted anywhere."
                    else if (r.unreadable.isEmpty()) "Up to date: ${r.total} items on ${r.devices} device${if (r.devices == 1) "" else "s"}."
                    else "Synced, but ${r.unreadable.size} device file(s) couldn't be opened. Is that device using an old sync password?"
            }
        } catch (e: SyncEngine.NeedsConfirm) {
            main.post {
                confirmDelete.value = e.deletions to e.total
                status.value = "Sync paused: it would delete ${e.deletions} of your ${e.total} items on all your devices."
            }
        } catch (e: SyncEngine.NeedsPassword) {
            main.post { need.value = if (e.firstDevice) Need.CREATE else Need.ENTER; status.value = "" }
        }
    }

    /** Sync a moment after edits, on resume, and every 5 minutes while the app is open. */
    fun kick(delayMs: Long = 0) {
        if (!auto.value || !ready || key == null || confirmDelete.value != null) return
        main.removeCallbacks(kickRunnable); main.postDelayed(kickRunnable, delayMs)
    }
    fun resumed() { main.removeCallbacks(tick); main.post(tick) }
    fun paused() { main.removeCallbacks(tick) }
}
