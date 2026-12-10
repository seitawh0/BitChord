package com.music.bitchord.data.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone
import java.util.UUID

/**
 * JellyChord sync between devices that share one local-account token.
 *
 * Each device keeps an append-only event log (plays, local playlists, profile name). The log is
 * stored on the Jellyfin server inside the user's DisplayPreferences (CustomPrefs), under one key
 * per device, so devices never overwrite each other's data. Syncing = push own log, read the logs
 * of the other devices, replay what is new. Events have unique ids, so nothing is counted twice.
 * Favourites and server playlists already live on Jellyfin and need no events.
 */
object JellySync {
    data class Session(val server: String, val userId: String, val jfToken: String)

    @Serializable
    data class Ev(val id: String, val t: Long, val d: String, val k: String, val a: String, val b: String = "", val n: Long = 0)

    @Serializable
    private data class Base(val ms: Long = 0, val cnt: Long = 0)

    data class Stats(val totalMs: Long, val plays: Long, val perItem: Map<String, Pair<Long, Long>>, val lastPlayed: Map<String, Long>)
    data class Playlist(val id: String, val name: String, val items: List<String>)
    data class Result(val ok: Boolean, val message: String, val newEvents: Int = 0)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val listSer = ListSerializer(Ev.serializer())
    private val lock = Any()

    private lateinit var dir: File
    private lateinit var device: String
    private lateinit var deviceName: String
    private var version = "0.0.8"
    private lateinit var tokenProvider: () -> String?
    private lateinit var sessionProvider: () -> Session?
    private var onProfileName: ((String) -> Unit)? = null

    private var own = mutableListOf<Ev>()
    private var base = Base()
    private var othersBase = Base()
    private val applied = LinkedHashSet<String>()
    private var others = listOf<Ev>()
    private var open: Pair<String, Long>? = null // itemId, start time

    /** [dir] is a private folder of the app, [token] gives the local-account token or null. */
    fun init(
        dir: File, deviceName: String, appVersion: String,
        token: () -> String?, session: () -> Session?, onProfileName: ((String) -> Unit)? = null,
    ) = synchronized(lock) {
        this.dir = dir.also { it.mkdirs() }
        this.deviceName = deviceName
        this.version = appVersion
        this.tokenProvider = token
        this.sessionProvider = session
        this.onProfileName = onProfileName
        val idFile = File(dir, "device-id")
        device = if (idFile.exists()) idFile.readText().trim() else UUID.randomUUID().toString().take(8).also { idFile.writeText(it) }
        own = runCatching { json.decodeFromString(listSer, File(dir, "events.json").readText()).toMutableList() }.getOrDefault(mutableListOf())
        base = runCatching { json.decodeFromString(Base.serializer(), File(dir, "base.json").readText()) }.getOrDefault(Base())
        applied.clear()
        runCatching { File(dir, "applied.txt").readLines().filter { it.isNotBlank() }.let(applied::addAll) }
        others = runCatching { json.decodeFromString(listSer, File(dir, "others.json").readText()) }.getOrDefault(emptyList())
        photoPending = runCatching { json.decodeFromString(Photo.serializer(), File(dir, "photo-pending.json").readText()) }.getOrNull()
    }

    // ---- recording -------------------------------------------------------------------------

    /** Call when a track becomes audible. The previous open play is closed with its real duration. */
    fun playStarted(itemId: String) = synchronized(lock) {
        closeOpen(null)
        if (ITEM.matches(itemId)) open = itemId to System.currentTimeMillis()
    }

    /** Call on pause/stop/exit if available. [maxMs] caps the listened time to the track length. */
    fun playStopped(maxMs: Long? = null) = synchronized(lock) { closeOpen(maxMs) }

    private fun closeOpen(maxMs: Long?) {
        val (item, start) = open ?: return
        open = null
        var ms = System.currentTimeMillis() - start
        if (maxMs != null && maxMs > 0) ms = minOf(ms, maxMs)
        ms = minOf(ms, 20 * 60_000L)
        if (ms < 5_000) return
        add(Ev(newId(), start, device, "play", item, "", ms))
    }

    fun playlistCreate(id: String, name: String) = add(Ev(newId(), now(), device, "plc", id, name))
    fun playlistRename(id: String, name: String) = add(Ev(newId(), now(), device, "pln", id, name))
    fun playlistDelete(id: String) = add(Ev(newId(), now(), device, "pld", id))
    fun playlistAdd(id: String, itemId: String) = add(Ev(newId(), now(), device, "pla", id, itemId))
    fun playlistRemove(id: String, itemId: String) = add(Ev(newId(), now(), device, "plr", id, itemId))
    fun profileName(name: String) = add(Ev(newId(), now(), device, "prof", "", name))

    /** Stable cross-device identity of a song file: same title and artist = same song. */
    fun likeKey(title: String, artist: String): String = norm(artist) + "|" + norm(title)
    private fun norm(v: String) = v.lowercase().filter { it.isLetterOrDigit() }

    /** A local (BitChord) favourite was set or cleared on this device. */
    fun localLike(key: String, liked: Boolean) = synchronized(lock) {
        if (key.length < 3) return@synchronized
        own.removeAll { (it.k == "lfa" || it.k == "lfr") && it.a == key } // only the newest state per song is kept
        add(Ev(newId(), now(), device, if (liked) "lfa" else "lfr", key))
    }

    data class LikeRec(val liked: Boolean, val t: Long, val fromOtherDevice: Boolean)

    /** Newest local-favourite state per song over the logs of all devices. */
    fun localLikes(): Map<String, LikeRec> = synchronized(lock) {
        val m = HashMap<String, LikeRec>()
        for (e in (own + others).sortedBy { it.t }) if (e.k == "lfa" || e.k == "lfr")
            m[e.a] = LikeRec(e.k == "lfa", e.t, e.d != device)
        m
    }

    /** Called after every sync with the merged local favourites; the platform applies them to its own files. */
    var onLocalLikes: ((Map<String, LikeRec>) -> Unit)? = null

    // ---- profile photo (small JPEG, base64, newest wins) ---------------------------------------
    @Serializable
    private data class Photo(val t: Long, val d: String, val b64: String)
    private var photoPending: Photo? = null
    var onPhoto: ((ByteArray) -> Unit)? = null

    /** [jpeg] should already be small (about 256 px). Uploaded on the next sync. */
    fun setPhoto(jpeg: ByteArray) = synchronized(lock) {
        photoPending = Photo(now(), device, java.util.Base64.getEncoder().encodeToString(jpeg))
        runCatching { File(dir, "photo-pending.json").writeText(json.encodeToString(Photo.serializer(), photoPending!!)) }
        Unit
    }

    private fun add(e: Ev) = synchronized(lock) {
        own.add(e); applied.add(e.id); persist()
    }

    // ---- derived state ---------------------------------------------------------------------

    /** Every listening event from all devices, for the Activity screen. */
    fun playEvents(): List<Ev> = synchronized(lock) { (own + others).filter { it.k == "play" }.distinctBy { it.id } }

    fun stats(): Stats = synchronized(lock) {
        val per = HashMap<String, Pair<Long, Long>>(); val last = HashMap<String, Long>()
        var total = base.ms + othersBase.ms; var plays = base.cnt + othersBase.cnt
        for (e in own + others) if (e.k == "play") {
            total += e.n; plays++
            val p = per[e.a] ?: (0L to 0L); per[e.a] = (p.first + e.n) to (p.second + 1)
            if (e.t > (last[e.a] ?: 0)) last[e.a] = e.t
        }
        Stats(total, plays, per, last)
    }

    /** Local playlists replayed from the logs of all devices, last write wins. */
    fun playlists(): List<Playlist> = synchronized(lock) {
        val all = (own + others).sortedBy { it.t }
        val names = HashMap<String, String>(); val items = HashMap<String, MutableList<String>>(); val gone = HashSet<String>()
        for (e in all) when (e.k) {
            "plc" -> { names[e.a] = e.b; gone.remove(e.a); items.getOrPut(e.a) { mutableListOf() } }
            "pln" -> names[e.a] = e.b
            "pld" -> gone.add(e.a)
            "pla" -> items.getOrPut(e.a) { mutableListOf() }.let { if (e.b !in it) it.add(e.b) }
            "plr" -> items[e.a]?.remove(e.b)
        }
        names.filterKeys { it !in gone }.map { (id, n) -> Playlist(id, n, items[id].orEmpty()) }
    }

    // ---- sync ------------------------------------------------------------------------------

    /** Blocking; run off the main thread. Pushes the own log, pulls the others, replays new plays to Jellyfin. */
    fun sync(): Result {
        val s = sessionProvider() ?: return Result(false, "Not signed in to Jellyfin")
        val token = tokenProvider() ?: return Result(false, "No local account token")
        return try {
            synchronized(lock) { closeOpen(null) }
            val prefId = "jcsync-" + sha(token).take(16)
            val url = "${s.server}/DisplayPreferences/$prefId?userId=${s.userId}&client=jellychord"
            val remote = request("GET", url, s, null)
            val dto = (json.parseToJsonElement(remote) as? JsonObject) ?: JsonObject(emptyMap())
            val prefs = (dto["CustomPrefs"] as? JsonObject).orEmpty()

            val incoming = mutableListOf<Ev>(); var ownRemote: List<Ev> = emptyList()
            for ((key, v) in prefs) {
                val text = v.jsonPrimitive.contentOrNull ?: continue
                if (!key.startsWith("dev-")) continue
                val evs = runCatching { json.decodeFromString(listSer, text) }.getOrDefault(emptyList())
                if (key == "dev-$device") ownRemote = evs else incoming += evs
            }
            val ob = prefs.entries.filter { it.key.startsWith("base-") && it.key != "base-$device" }.mapNotNull {
                runCatching { json.decodeFromString(Base.serializer(), it.value.jsonPrimitive.content) }.getOrNull()
            }
            synchronized(lock) { othersBase = Base(ob.sumOf { it.ms }, ob.sumOf { it.cnt }) }
            val fresh: List<Ev>
            synchronized(lock) {
                // Anything the server has of our own log that we lost locally (reinstall) comes back.
                val have = own.map { it.id }.toHashSet()
                ownRemote.filter { it.id !in have }.forEach { own.add(it); applied.add(it.id) }
                others = incoming.distinctBy { it.id }
                fresh = others.filter { it.id !in applied }
            }
            var newest: Ev? = null
            for (e in fresh) {
                if (e.k == "play" && ITEM.matches(e.a)) runCatching {
                    request("POST", "${s.server}/Users/${s.userId}/PlayedItems/${e.a}?datePlayed=${iso(e.t)}", s, null)
                }
                if (e.k == "prof" && (newest == null || e.t > newest!!.t)) newest = e
                synchronized(lock) { applied.add(e.id) }
            }
            newest?.let { onProfileName?.invoke(it.b) }

            var photoOut: String? = null
            val remotePhoto = (prefs["photo"] as? JsonPrimitive)?.contentOrNull
                ?.let { runCatching { json.decodeFromString(Photo.serializer(), it) }.getOrNull() }
            val pend = synchronized(lock) { photoPending }
            if (pend != null && (remotePhoto == null || pend.t >= remotePhoto.t)) {
                photoOut = json.encodeToString(Photo.serializer(), pend)
                synchronized(lock) { photoPending = null; File(dir, "photo-pending.json").delete() }
            } else if (remotePhoto != null && remotePhoto.d != device && remotePhoto.t > File(dir, "photo-t").let { f -> f.takeIf { it.exists() }?.readText()?.toLongOrNull() ?: 0L }) {
                runCatching { onPhoto?.invoke(java.util.Base64.getDecoder().decode(remotePhoto.b64)) }
                File(dir, "photo-t").writeText(remotePhoto.t.toString())
            }

            val ownJson: String
            synchronized(lock) { foldOld(); ownJson = json.encodeToString(listSer, own); persist() }
            val out = LinkedHashMap<String, JsonElement>(prefs)
            out["dev-$device"] = JsonPrimitive(ownJson)
            out["base-$device"] = JsonPrimitive(json.encodeToString(Base.serializer(), base))
            out["name-$device"] = JsonPrimitive(deviceName)
            photoOut?.let { out["photo"] = JsonPrimitive(it) }
            val body = JsonObject(
                dto.toMutableMap().also {
                    it["Id"] = JsonPrimitive(prefId); it["Client"] = JsonPrimitive("jellychord")
                    it["CustomPrefs"] = JsonObject(out)
                },
            ).toString()
            request("POST", url, s, body)
            runCatching { onLocalLikes?.invoke(localLikes()) }
            Result(true, "Synced", fresh.size)
        } catch (t: Throwable) {
            Result(false, t.message ?: t.javaClass.simpleName)
        }
    }

    private fun foldOld() {
        val cutoff = now() - 120L * 86_400_000
        val old = own.filter { it.k == "play" && it.t < cutoff }
        if (old.isNotEmpty()) { base = Base(base.ms + old.sumOf { it.n }, base.cnt + old.size); own.removeAll(old.toSet()) }
        if (own.size > 4000) {
            val extra = own.filter { it.k == "play" }.sortedBy { it.t }.take(own.size - 4000)
            base = Base(base.ms + extra.sumOf { it.n }, base.cnt + extra.size); own.removeAll(extra.toSet())
        }
    }

    private fun persist() {
        runCatching {
            File(dir, "events.json").writeText(json.encodeToString(listSer, own))
            File(dir, "base.json").writeText(json.encodeToString(Base.serializer(), base))
            File(dir, "others.json").writeText(json.encodeToString(listSer, others))
            File(dir, "applied.txt").writeText(applied.toList().takeLast(30000).joinToString("\n"))
        }
    }

    // ---- helpers ---------------------------------------------------------------------------

    private val ITEM = Regex("[0-9a-fA-F]{32}")
    private fun now() = System.currentTimeMillis()
    private fun newId() = "$device-${now()}-${UUID.randomUUID().toString().take(4)}"
    private fun sha(v: String) = MessageDigest.getInstance("SHA-256").digest(v.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun iso(t: Long) = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'").apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(t))

    private fun request(method: String, url: String, s: Session, body: String?): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method; c.connectTimeout = 10_000; c.readTimeout = 20_000
        c.setRequestProperty(
            "Authorization",
            "MediaBrowser Client=\"JellyChord\", Device=\"$deviceName\", DeviceId=\"jellychord-$device\", Version=\"$version\", Token=\"${s.jfToken}\"",
        )
        if (body != null) {
            c.doOutput = true; c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toByteArray()) }
        }
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        check(code in 200..299) { "Jellyfin: HTTP $code" }
        return text
    }
}
