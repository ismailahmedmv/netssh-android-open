package com.picad.netssh

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Provider choice, the sync key, automatic sync and the state the Sync screen shows. Every function returns at once. */
object SyncCenter {
    enum class Need { NONE, CREATE, ENTER }
    /** [lastWritten]: when the device last changed something in the vault. For this device, when it last synced. */
    data class Device(val name: String, val platform: String, val lastWritten: Long, val thisDevice: Boolean)

    /** sync.json. The recover flags stay set until the lost data was put back from the ledger. */
    @Serializable private data class Prefs(val deviceId: String = newId(), val provider: String = "off", val auto: Boolean = true, val lastSync: Long? = null,
        val vaultSeen: Long = 0, val secretsSeen: Long = 0, val recoverVault: Boolean = false, val recoverSecrets: Boolean = false)

    private val _provider = MutableStateFlow("off"); private val _auto = MutableStateFlow(true); private val _busy = MutableStateFlow(false)
    private val _connecting = MutableStateFlow(false); private val _connected = MutableStateFlow(false); private val _status = MutableStateFlow("")
    private val _need = MutableStateFlow(Need.NONE); private val _lastSync = MutableStateFlow<Long?>(null); private val _devices = MutableStateFlow<List<Device>>(emptyList())

    /** "off" or "gdrive" (iCloud is Apple-only). */
    val provider: StateFlow<String> = _provider.asStateFlow()
    val auto: StateFlow<Boolean> = _auto.asStateFlow()
    val busy: StateFlow<Boolean> = _busy.asStateFlow()
    /** Waiting for the user to finish in the browser. */
    val connecting: StateFlow<Boolean> = _connecting.asStateFlow()
    val googleConnected: StateFlow<Boolean> = _connected.asStateFlow()
    val status: StateFlow<String> = _status.asStateFlow()
    private val _problem = MutableStateFlow(false)
    /** Whether [status] tells of something that went wrong. */
    val problem: StateFlow<Boolean> = _problem.asStateFlow()
    private fun say(text: String, problem: Boolean = false) { _problem.value = problem; _status.value = text }

    val need: StateFlow<Need> = _need.asStateFlow()
    val lastSync: StateFlow<Long?> = _lastSync.asStateFlow()
    /** This device first, then the last active. Filled by the first sync after start. */
    val devices: StateFlow<List<Device>> = _devices.asStateFlow()

    private val _confirm = MutableStateFlow<Pair<Int, Int>?>(null)
    /** (deletions, total) when a sync stopped to ask before deleting most of the vault everywhere. Automatic sync waits meanwhile.
     *  Answered by [keepVault] or [confirmDeletes]. */
    val confirmDelete: StateFlow<Pair<Int, Int>?> = _confirm.asStateFlow()

    private lateinit var dir: File
    private lateinit var deviceName: String
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var prefs = Prefs()
    private var exec: ScheduledThreadPoolExecutor? = null
    private var pending: Future<*>? = null
    private var engine: SyncEngine? = null                           // only used on the sync thread
    private val seen = HashMap<String, String>()                     // other devices' files from this sync
    private val applying = ThreadLocal.withInitial { false }         // true while this thread writes remote changes
    internal var editDelayMs = 3_000L
    internal var tickMs = 300_000L

    /** Call once at start, after Secrets.init and Vault.init with the same [dir]. */
    fun init(dir: File, deviceName: String = AppDirs.computerName) {
        close(); this.dir = dir; this.deviceName = deviceName; engine = null; seen.clear()
        val f = File(dir, "sync.json")
        prefs = f.takeIf { it.exists() }?.let { runCatching { json.decodeFromString<Prefs>(it.readText()) }.getOrNull() } ?: Prefs()
        val badVault = newest("vault-unreadable-"); val badSecrets = newest("secrets-unreadable-"); val synced = ledgerFile.exists()
        save { it.copy(vaultSeen = badVault, secretsSeen = badSecrets,
            recoverVault = it.recoverVault || badVault > it.vaultSeen || synced && !File(dir, "vault.json").exists(),
            recoverSecrets = it.recoverSecrets || badSecrets > it.secretsSeen || synced && !File(dir, "secrets.json").exists()) }
        _provider.value = prefs.provider; _auto.value = prefs.auto; _lastSync.value = prefs.lastSync; _connected.value = GoogleDrive.connected
        _busy.value = false; _connecting.value = false; say(""); _need.value = Need.NONE; _devices.value = emptyList(); _confirm.value = null
        exec = ScheduledThreadPoolExecutor(1, { r -> Thread(r, "sync").apply { isDaemon = true } }, ThreadPoolExecutor.DiscardPolicy()).apply {
            removeOnCancelPolicy = true; scheduleWithFixedDelay({ kick() }, 0, tickMs, TimeUnit.MILLISECONDS)
        }
        val edited = { if (!applying.get()) kick(editDelayMs) }
        Vault.onChange = edited; Secrets.onChange = edited
    }

    /** Stops automatic sync, when the app closes. */
    fun close() { Vault.onChange = null; Secrets.onChange = null; GoogleDrive.cancel(); exec?.shutdownNow(); exec?.awaitTermination(2, TimeUnit.SECONDS); exec = null }

    private fun newest(prefix: String) = dir.list().orEmpty().filter { it.startsWith(prefix) }.maxOfOrNull { it.removePrefix(prefix).removeSuffix(".json").toLongOrNull() ?: 0 } ?: 0
    @Synchronized private fun save(f: (Prefs) -> Prefs) { prefs = f(prefs); writeAtomic(File(dir, "sync.json"), json.encodeToString(Prefs.serializer(), prefs)) }

    private var key: ByteArray?
        get() = Secrets.get("sync-key-v2-gdrive")?.let { SyncCrypto.unb64(it) }
        set(v) = Secrets.set("sync-key-v2-gdrive", v?.let { SyncCrypto.b64(it) })

    val ready get() = provider.value == "gdrive" && googleConnected.value

    fun setProvider(p: String) {
        _provider.value = p; save { it.copy(provider = p) }; say(""); _need.value = Need.NONE; _confirm.value = null
        if (p == "off") GoogleDrive.cancel()
        syncNow()
    }
    fun setAuto(v: Boolean) { _auto.value = v; save { it.copy(auto = v) }; kick() }

    /** Opens the browser to sign in to Google, then syncs. See [connecting] and [status]. */
    fun connect() = connect { GoogleDrive.connect() }
    internal fun connect(signIn: () -> String?) {
        if (!GoogleDrive.configured) { say("Google Drive isn't available in this version.", true); return }
        if (!_connecting.compareAndSet(false, true)) return
        say("")
        thread(name = "google-sign-in", isDaemon = true) {
            val err = try { signIn() } catch (e: Exception) { e.message ?: "Google sign-in failed." }
            _connected.value = GoogleDrive.connected; say(err ?: "Google Drive connected.", err != null); _connecting.value = false
            if (err == null) syncNow()
        }
    }
    fun cancelConnect() = GoogleDrive.cancel()
    fun disconnect() {
        GoogleDrive.disconnect(); _connected.value = false; _need.value = Need.NONE; _devices.value = emptyList(); _confirm.value = null
        say("Google Drive disconnected. Your data stays on this device.")
        exec?.execute { engine = null }
    }
    fun forgetKey() { key = null; _need.value = Need.ENTER; _confirm.value = null; say("Sync password removed from this device.") }

    /** Creates the vault ([Need.CREATE]) or opens it ([Need.ENTER]) with [pw], then syncs. */
    fun submitPassword(pw: String) {
        if (!ready) return
        _busy.value = true
        run {
            val k = engine().unlock(pw)
            if (k == null) { _need.value = Need.ENTER; say("That's not the sync password for this vault.", true) }
            else { key = k; _need.value = Need.NONE; runSync() }
        }
    }

    fun syncNow() { if (ready && _busy.compareAndSet(false, true)) run { runSync() } }
    /** The user agreed to the deletions in [confirmDelete]. */
    fun confirmDeletes() = answer { runSync(allowMassDelete = true) }
    /** The user wants to keep the items: puts them back on this device as they were at its last sync, then syncs. */
    fun keepVault() = answer { save { it.copy(recoverVault = true) }; runSync() }
    private fun answer(what: () -> Unit) {
        if (!ready || _confirm.value == null) return
        _confirm.value = null; _busy.value = true; run(what)
    }

    /** An automatic sync: a moment after edits, and every 5 minutes. Also good to call when the window gets focus. */
    @Synchronized fun kick(delayMs: Long = 0) {
        if (!wanted()) return
        pending?.cancel(false)
        pending = exec?.schedule({ if (wanted()) work { runSync() } }, delayMs, TimeUnit.MILLISECONDS)
    }
    // Without a key one try is enough: it finds out which password to ask for.
    private fun wanted() = auto.value && ready && confirmDelete.value == null && (key != null || need.value == Need.NONE)

    private fun run(what: () -> Unit) { val e = exec; if (e == null) _busy.value = false else e.execute { work(what) } }
    private fun work(what: () -> Unit) {
        _busy.value = true
        try { what() }
        catch (e: GoogleDrive.NeedsConnect) { if (_connected.value) { _connected.value = GoogleDrive.connected; say(e.message!!, true) } }
        catch (e: Exception) { if (ready) say(e.message ?: "Sync failed.", true) }
        finally { _busy.value = false }
    }

    private val ledgerFile get() = File(dir, "sync-ledger-gdrive.nsv")
    private object Ledger : LedgerIO {
        override fun load() = ledgerFile.takeIf { it.exists() }?.readText()
        override fun save(text: String) = writeAtomic(ledgerFile, text)
    }

    /** Remote changes come in through here: they must not start another sync. */
    private fun <T> quietly(f: () -> T): T { applying.set(true); try { return f() } finally { applying.set(false) } }
    private object Adapter : VaultAdapter by DesktopVaultAdapter {
        override fun apply(records: List<Rec>) = quietly { DesktopVaultAdapter.apply(records) }
    }
    /** Remembers the device files that the engine reads, for the device list. */
    private class Watched(val store: SyncStore) : SyncStore by store {
        override fun read(name: String) = store.read(name).also { if (it != null && name.startsWith("dev-")) seen[name] = it }
    }

    private fun engine(): SyncEngine = engine ?: SyncEngine(Watched(DriveStore()), prefs.deviceId, deviceName, "windows", Adapter, Ledger).also { engine = it }

    private fun runSync(allowMassDelete: Boolean = false) {
        if (!ready) return
        try {
            val k = key; seen.clear(); var restored = 0
            // Before the merge, or it would take lost data for deletions.
            if (k != null) engine().ledger(k).takeIf { it.isNotEmpty() }?.let { l ->
                restored = quietly { DesktopVaultAdapter.restore(l, prefs.recoverVault, prefs.recoverSecrets) }
                recovered()
            }
            val r = engine().sync(k, allowMassDelete)
            recovered(); _confirm.value = null
            val now = System.currentTimeMillis(); save { it.copy(lastSync = now) }
            if (!ready) return                                       // disconnected meanwhile: keep that message
            _lastSync.value = now; _need.value = Need.NONE; _devices.value = devices(k!!, now)
            say(if (restored > 0) "$restored item${if (restored == 1) "" else "s"} put back on this device. Nothing was deleted anywhere."
                else if (r.unreadable.isEmpty()) "Up to date: ${r.total} items on ${r.devices} device${if (r.devices == 1) "" else "s"}."
                else "Synced, but ${r.unreadable.size} device file(s) couldn't be opened. Is that device using an old sync password?", r.unreadable.isNotEmpty())
        } catch (e: SyncEngine.NeedsConfirm) {
            if (ready) { _confirm.value = e.deletions to e.total; say("Sync paused: it would delete ${e.deletions} of your ${e.total} items on all your devices.", true) }
        } catch (e: SyncEngine.NeedsPassword) {
            if (ready) { _need.value = if (e.firstDevice) Need.CREATE else Need.ENTER; say("") }
        }
    }
    private fun recovered() { if (prefs.recoverVault || prefs.recoverSecrets) save { it.copy(recoverVault = false, recoverSecrets = false) } }

    private fun devices(key: ByteArray, now: Long) = listOf(Device(deviceName, "windows", now, true)) + seen.mapNotNull { (name, text) -> runCatching {
        val o = Json.parseToJsonElement(String(SyncCrypto.unseal(key, text, name)!!)).jsonObject
        fun s(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull ?: ""
        Device(s("name").ifBlank { "Unknown device" }, s("platform"), s("writtenAt").toLongOrNull() ?: 0, false)
    }.getOrNull() }.sortedByDescending { it.lastWritten }
}
