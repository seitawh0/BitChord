package com.music.bitchord.data.jellyfin

import com.music.bitchord.data.innertube.InnertubeParser
import com.music.bitchord.data.model.ArtistPage
import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.BrowseItem
import com.music.bitchord.data.model.BrowseType
import com.music.bitchord.data.model.HomeFeed
import com.music.bitchord.data.model.HomeShelf
import com.music.bitchord.data.model.LibraryPage
import com.music.bitchord.data.model.SearchFilter
import com.music.bitchord.data.model.SearchResult
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.TopPick
import com.music.bitchord.data.model.TopPickKind
import com.music.bitchord.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * JellyChord: Jellyfin as BitChord's music catalogue, shared by Android and desktop.
 *
 * Ids that leave this file look like the ones the rest of the app already understands:
 *  - a track's `Song.videoId` is the raw Jellyfin item id (32 hex digits);
 *  - albums are `MPREb_<id>`, artists `UC<id>`, playlists `VL<id>`.
 *
 * Only the access token is stored, never the password. Storage is injected through
 * [JellyfinStore] because Android and desktop keep secrets in different places.
 */
object JellyfinBackend {

    data class Session(val server: String, val userId: String, val userName: String, val token: String)

    /** Where the session lives between launches. */
    interface JellyfinStore {
        fun load(): Session?
        fun save(session: Session?)
        /** Small on/off settings that outlive a sign-out ("youtube", "autoLiked"). */
        fun loadFlag(key: String): Boolean = false
        fun saveFlag(key: String, value: Boolean) {}
        /** The last answer of a list the server gave, so it can still be shown offline. */
        fun loadCache(key: String): String? = null
        fun saveCache(key: String, text: String) {}
    }

    private const val ALBUM = "MPREb_"
    private const val ARTIST = "UC"
    private const val PLAYLIST = "VL"
    /** The two library pages that are not an item on the server. They look like playlist ids so the app opens them as playlists. */
    const val LIKED = "VLjf-liked"
    const val TRACKS = "VLjf-tracks"
    const val ACTIVITY = "VLjf-activity"
    private const val FIELDS = "PrimaryImageAspectRatio,ProductionYear,DateCreated"
    private val ITEM_ID = Regex("[0-9a-fA-F]{32}")

    private val json = Json { ignoreUnknownKeys = true }
    private val JSON_TYPE = "application/json".toMediaType()
    private val http: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    @Volatile private var store: JellyfinStore? = null
    @Volatile var deviceName: String = "Android"
    @Volatile var deviceId: String = "jellychord-device"

    private val _session = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = _session
    val isSignedIn: Boolean get() = _session.value != null

    private val _youtubeEnabled = MutableStateFlow(false)
    /** Whether YouTube Music is switched on next to Jellyfin. Off by default: Jellyfin is the only catalogue. */
    val youtubeEnabled: StateFlow<Boolean> = _youtubeEnabled

    private val _searchScope = MutableStateFlow(0)
    /** Search scope when YouTube Music is on: 0 = All, 1 = YouTube only, 2 = Jellyfin only. */
    val searchScope: StateFlow<Int> = _searchScope
    fun setSearchScope(scope: Int) { _searchScope.value = scope }
    /** Search answers from Jellyfin alone: YouTube is off, or the scope is set to Jellyfin. */
    val jfSearchOnly: Boolean get() = jfOnly || (isSignedIn && _searchScope.value == 2)

    private val _autoDownloadLiked = MutableStateFlow(false)
    /** Whether every liked song is saved to the device as it is liked. */
    val autoDownloadLiked: StateFlow<Boolean> = _autoDownloadLiked

    fun setYoutubeEnabled(on: Boolean) {
        _youtubeEnabled.value = on
        runCatching { store?.saveFlag("youtube", on) }
    }

    fun setAutoDownloadLiked(on: Boolean) {
        _autoDownloadLiked.value = on
        runCatching { store?.saveFlag("autoLiked", on) }
    }

    /**
     * True when Jellyfin is the catalogue in use. Repositories check this before touching YouTube.
     * Switching YouTube on in Sources hands the catalogue back to YouTube; Jellyfin tracks
     * that are already in a queue or a download still play ([isSignedIn] and [owns] decide that).
     */
    val active: Boolean get() = isSignedIn
    /** Jellyfin serves search and artist pages only while YouTube Music is off. */
    val jfOnly: Boolean get() = isSignedIn && !_youtubeEnabled.value

    /** Whether [id] is one of ours rather than a YouTube video id. */
    fun owns(id: String): Boolean = ITEM_ID.matches(id)
    /** A browse id minted by us (UC<id> / MPREb_<id> / VL<id>), as opposed to a YouTube one. */
    fun ownsBrowse(b: String): Boolean = isSignedIn && (owns(b.removePrefix(ARTIST)) || owns(b.removePrefix(ALBUM)) || owns(b.removePrefix(PLAYLIST)))

    fun init(store: JellyfinStore, deviceName: String, deviceId: String) {
        this.store = store
        this.deviceName = deviceName
        this.deviceId = deviceId
        _session.value = runCatching { store.load() }.getOrNull()
        _youtubeEnabled.value = runCatching { store.loadFlag("youtube") }.getOrDefault(false)
        _autoDownloadLiked.value = runCatching { store.loadFlag("autoLiked") }.getOrDefault(false)
    }

    // ---- sign-in ---------------------------------------------------------------------------

    /** `192.168.1.5:8096` and `https://jf.example.com/` both become a base URL without a trailing slash. */
    fun normalizeServer(input: String): String =
        input.trim().trimEnd('/').let { if ("://" in it) it else "http://$it" }

    suspend fun login(serverInput: String, user: String, password: String): Result<Session> = runCatching {
        val server = normalizeServer(serverInput)
        require(server.length > "http://".length) { "Enter the server address" }
        val body = buildString {
            append("{\"Username\":").append(quote(user.trim()))
            append(",\"Pw\":").append(quote(password)).append('}')
        }
        val reply = withContext(Dispatchers.IO) {
            val request = Request.Builder().url("$server/Users/AuthenticateByName")
                .header("Authorization", authHeader(null))
                .post(body.toRequestBody(JSON_TYPE)).build()
            http.newCall(request).execute().use { res ->
                when (res.code) {
                    200 -> json.parseToJsonElement(res.body.string()).jsonObject
                    401 -> error("Wrong username or password")
                    else -> error("Jellyfin: HTTP ${res.code}")
                }
            }
        }
        val token = reply.str("AccessToken") ?: error("The server returned no token")
        val userObj = reply["User"]?.jsonObject
        val session = Session(
            server = server,
            userId = userObj?.str("Id") ?: error("The server returned no user"),
            userName = userObj.str("Name") ?: user.trim(),
            token = token,
        )
        store?.save(session)
        _session.value = session
        session
    }

    fun logout() {
        store?.save(null)
        _session.value = null
    }

    // ---- URLs ------------------------------------------------------------------------------

    /** The original file, untranscoded: it starts at once and seeks freely. */
    fun streamUrl(itemId: String): String? = _session.value?.let {
        "${it.server}/Audio/$itemId/stream?static=true&api_key=${it.token}"
    }

    /** The original file as a download. */
    fun downloadUrl(itemId: String): String? = _session.value?.let {
        "${it.server}/Items/$itemId/Download?api_key=${it.token}"
    }

    private fun imageUrl(itemId: String?, tag: String?): String? {
        val s = _session.value ?: return null
        if (itemId == null || tag == null) return null
        return "${s.server}/Items/$itemId/Images/Primary?maxHeight=600&quality=90&tag=$tag"
    }

    // ---- reads -----------------------------------------------------------------------------

    suspend fun search(query: String, filter: SearchFilter): List<SearchResult> {
        val q = enc(query)
        return when (filter) {
            SearchFilter.ALBUMS -> items("IncludeItemTypes=MusicAlbum&SearchTerm=$q&Limit=40").map { SearchResult.Browse(browse(it)) }
            SearchFilter.ARTISTS -> artistItems("SearchTerm=$q&Limit=40").map { SearchResult.Browse(browse(it)) }
            SearchFilter.PLAYLISTS -> items("IncludeItemTypes=Playlist&MediaTypes=Audio&SearchTerm=$q&Limit=40").map { SearchResult.Browse(browse(it)) }
            SearchFilter.VIDEOS, SearchFilter.LIBRARY -> emptyList()
            SearchFilter.SONGS -> items("IncludeItemTypes=Audio&SearchTerm=$q&Limit=50").map { SearchResult.Track(song(it)) }
            SearchFilter.ALL -> {
                val songs = items("IncludeItemTypes=Audio&SearchTerm=$q&Limit=25").map { SearchResult.Track(song(it)) }
                val albums = items("IncludeItemTypes=MusicAlbum&SearchTerm=$q&Limit=8").map { SearchResult.Browse(browse(it)) }
                val artists = artistItems("SearchTerm=$q&Limit=8").map { SearchResult.Browse(browse(it)) }
                artists + albums + songs
            }
        }
    }

    /** Tracks of an album, playlist, or an artist's songs — whichever the prefixed id names. */
    suspend fun collection(browseId: String): Pair<BrowseItem?, List<Song>> {
        if (browseId == LIKED) {
            return null to items("IncludeItemTypes=Audio&Filters=IsFavorite&SortBy=DateCreated&SortOrder=Descending&Limit=5000", "liked").map(::song)
        }
        if (browseId == ACTIVITY) {
            // JellyChord: what was played lately, newest first.
            return null to items("IncludeItemTypes=Audio&Filters=IsPlayed&SortBy=DatePlayed&SortOrder=Descending&Limit=200").map(::song)
        }
        if (browseId == TRACKS) {
            return null to items("IncludeItemTypes=Audio&SortBy=SortName&Limit=10000").map(::song)
        }
        val id = rawId(browseId)
        val head = get("/Users/${uid()}/Items/$id").let(::browse)
        return when {
            browseId.startsWith(ALBUM) -> head to items("ParentId=$id&IncludeItemTypes=Audio&SortBy=ParentIndexNumber,IndexNumber,SortName&Limit=500").map(::song)
            browseId.startsWith(PLAYLIST) -> head to items("ParentId=$id&IncludeItemTypes=Audio&Limit=500").map(::song)
            else -> head to items("ArtistIds=$id&IncludeItemTypes=Audio&SortBy=Album,SortName&Limit=200").map(::song)
        }
    }

    /** What an album, playlist or artist page calls itself. */
    fun header(item: BrowseItem?): InnertubeParser.BrowseHeader? =
        item?.let { InnertubeParser.BrowseHeader(it.title, it.subtitle, it.thumbnailUrl) }

    suspend fun artistAlbums(browseId: String): List<BrowseItem> =
        items("ArtistIds=${rawId(browseId)}&IncludeItemTypes=MusicAlbum&SortBy=ProductionYear,SortName&SortOrder=Descending&Limit=100").map(::browse)

    suspend fun artistPage(browseId: String): ArtistPage {
        val (head, songs) = collection(browseId)
        val albums = artistAlbums(browseId)
        return ArtistPage(
            songs = songs.take(20),
            moreSongsBrowseId = null,
            sections = if (albums.isEmpty()) emptyList() else listOf(
                HomeShelf("Albums", albums.map { ShelfItem(it.title, it.subtitle, it.thumbnailUrl, videoId = null, browseId = it.browseId) }),
            ),
            thumbnailUrl = head?.thumbnailUrl,
            name = head?.title,
        )
    }

    /**
     * New from <artist>, Recently added, Jump back in, For you, then History and Most played.
     * Shelves with nothing in them are left out, so a fresh server shows only what it has.
     */
    suspend fun home(): HomeFeed {
        val shelves = buildList {
            // The artist of the album that arrived last, with everything of theirs on the server.
            val newest = items("IncludeItemTypes=MusicAlbum&SortBy=DateCreated&SortOrder=Descending&Limit=1").firstOrNull()
            val lead = (newest?.arr("AlbumArtists")?.firstOrNull() ?: newest?.arr("ArtistItems")?.firstOrNull())?.jsonObject
            val leadId = lead.str("Id")
            val leadName = lead.str("Name")
            if (leadId != null && leadName != null) {
                shelf(
                    "New from $leadName",
                    "ArtistIds=$leadId&IncludeItemTypes=MusicAlbum&SortBy=PremiereDate,ProductionYear,DateCreated&SortOrder=Descending&Limit=20",
                )?.let { add(it) }
            }
            shelf("Recently added", "IncludeItemTypes=MusicAlbum&SortBy=DateCreated&SortOrder=Descending&Limit=20")?.let { add(it) }

            // Albums of what is played most, most-played first.
            val most = items("IncludeItemTypes=Audio&Filters=IsPlayed&SortBy=PlayCount&SortOrder=Descending&Limit=60")
            val jumpBack = most
                .filter { it.str("AlbumId") != null }
                .groupBy { it.str("AlbumId")!! }
                .entries.sortedByDescending { it.value.size }
                .take(12)
                .map { (albumId, tracks) ->
                    val t = tracks.first()
                    ShelfItem(
                        title = t.str("Album") ?: "?",
                        subtitle = t.str("AlbumArtist") ?: "",
                        thumbnailUrl = imageUrl(albumId, t.str("AlbumPrimaryImageTag")),
                        videoId = null,
                        browseId = ALBUM + albumId,
                    )
                }
            if (jumpBack.isNotEmpty()) add(HomeShelf("Jump back in", jumpBack))

            shelf("For you", "IncludeItemTypes=MusicAlbum&SortBy=Random&Limit=20")?.let { add(it) }
            val played = items("IncludeItemTypes=Audio&Filters=IsPlayed&SortBy=DatePlayed&SortOrder=Descending&Limit=20")
            if (played.isNotEmpty()) add(HomeShelf("History", played.map(::songCard)))
            if (most.isNotEmpty()) add(HomeShelf("Most played", most.take(20).map(::songCard)))
        }
        return HomeFeed(shelves, continuation = null)
    }

    // ---- top picks ---------------------------------------------------------------------------

    /**
     * Home's lead row of tall cards: the newest albums on the server, alternating with artists
     * the listener plays most (or random ones, until there is a history to read).
     */
    suspend fun topPicks(): List<TopPick> {
        val albums = items("IncludeItemTypes=MusicAlbum&SortBy=DateCreated&SortOrder=Descending&Limit=6")
            .take(3)
            .map { o ->
                val id = o.str("Id").orEmpty()
                TopPick(
                    kind = TopPickKind.LATEST_RELEASE,
                    title = o.str("Name") ?: "?",
                    subtitle = listOfNotNull("Album", o.str("ProductionYear")).joinToString(" • "),
                    artistName = o.str("AlbumArtist"),
                    images = listOfNotNull(imageUrl(id, primaryTag(o))),
                    browseId = ALBUM + id,
                )
            }
        val played = runCatching {
            items("IncludeItemTypes=Audio&Filters=IsPlayed&SortBy=PlayCount&SortOrder=Descending&Limit=60")
        }.getOrDefault(emptyList())
        val favouriteIds = played
            .flatMap { it.arr("ArtistItems").map { a -> a.jsonObject.str("Id") } }
            .filterNotNull()
            .groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.value }.map { it.key }
            .take(3)
        val artistObjects = if (favouriteIds.isNotEmpty()) {
            favouriteIds.mapNotNull { id -> runCatching { get("/Users/${uid()}/Items/$id") }.getOrNull() }
        } else {
            artistItems("SortBy=Random&Limit=3")
        }
        val artists = artistObjects.mapNotNull { o ->
            val id = o.str("Id") ?: return@mapNotNull null
            val name = o.str("Name") ?: return@mapNotNull null
            // JellyChord: many artists have no photo on the server; fall back to one of their album covers.
            val photo = imageUrl(id, primaryTag(o)) ?: runCatching {
                items("IncludeItemTypes=MusicAlbum&ArtistIds=$id&Limit=1").firstOrNull()
                    ?.let { a -> imageUrl(a.str("Id"), primaryTag(a)) }
            }.getOrNull()
            TopPick(
                kind = TopPickKind.FEATURED_ARTIST,
                title = name,
                subtitle = if (favouriteIds.isNotEmpty()) "Your most played, shuffled" else "From your library, shuffled",
                artistName = name,
                artistBrowseId = ARTIST + id,
                images = listOfNotNull(photo),
                browseId = ARTIST + id,
            )
        }
        return buildList {
            for (i in 0 until maxOf(albums.size, artists.size)) {
                albums.getOrNull(i)?.let { add(it) }
                artists.getOrNull(i)?.let { add(it) }
            }
        }
    }

    /** Every liked song, for saving them to the device. Falls back to the kept list when offline. */
    suspend fun likedSongs(): List<Song> = collection(LIKED).second

    // ---- explore ---------------------------------------------------------------------------

    /** Marks a genre's browse id, so Explore can tell a Jellyfin genre from a YouTube mood. */
    const val GENRE = "JFGENRE:"

    /** Every genre on the server as one Explore grid, in name order. */
    suspend fun exploreGenres(): List<com.music.bitchord.data.model.MoodGenreSection> {
        val genres = get("/MusicGenres?userId=${uid()}&SortBy=SortName&SortOrder=Ascending&Limit=120")
            .arr("Items").mapNotNull { it.jsonObject.str("Name") }
        if (genres.isEmpty()) return emptyList()
        return listOf(
            com.music.bitchord.data.model.MoodGenreSection(
                "Genres",
                genres.map { com.music.bitchord.data.model.MoodGenre(it, GENRE + it, null) },
            ),
        )
    }

    /** What one genre holds: its artists, its albums and a handful of its songs. */
    suspend fun genreShelves(browseId: String): List<HomeShelf> {
        val g = enc(browseId.removePrefix(GENRE))
        return buildList {
            val artists = artistItems("Genres=$g&SortBy=Random&Limit=20")
            if (artists.isNotEmpty()) add(HomeShelf("Artists", artists.map { card(browse(it)) }))
            shelf("Albums", "IncludeItemTypes=MusicAlbum&Genres=$g&SortBy=Random&Limit=30")?.let { add(it) }
            val songs = items("IncludeItemTypes=Audio&Genres=$g&SortBy=Random&Limit=20")
            if (songs.isNotEmpty()) add(HomeShelf("Songs", songs.map(::songCard)))
        }
    }

    suspend fun recentlyPlayed(): List<Song> =
        items("IncludeItemTypes=Audio&Filters=IsPlayed&SortBy=DatePlayed&SortOrder=Descending&Limit=50").map(::song)

    suspend fun library(): LibraryPage {
        // Each part loads on its own: one slow or failing request (the 10 000-track list
        // above all) must not leave Albums and Playlists empty.
        suspend fun <T> part(default: T, block: suspend () -> T): T = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            default
        }
        val albumItems = items("IncludeItemTypes=MusicAlbum&SortBy=SortName&Limit=5000", "albums")
        val liked = part(emptyList()) { items("IncludeItemTypes=Audio&Filters=IsFavorite&SortBy=SortName&Limit=5000", "liked-sorted").map(::song) }
        val tracks = part(emptyList()) { items("IncludeItemTypes=Audio&SortBy=SortName&Limit=10000", "tracks").map(::song) }
        val shelves = buildList {
            add(HomeShelf("Albums", albumItems.map { card(browse(it)) }))
            part<HomeShelf?>(null) { shelf("Playlists", "IncludeItemTypes=Playlist&MediaTypes=Audio&SortBy=SortName&Limit=200", "playlists") }?.let { add(it) }
        }
        return LibraryPage(liked, tracks, shelves)
    }

    suspend fun radio(itemId: String): List<Song> =
        get("/Items/$itemId/InstantMix?userId=${uid()}&Limit=50&Fields=$FIELDS")
            .arr("Items").map { song(it.jsonObject) }

    /** What the Activity screen needs to know about a played track. */
    data class StatMeta(val id: String, val title: String, val artist: String, val artists: List<String>, val thumb: String?, val genres: List<String>)

    suspend fun statsMeta(ids: List<String>): List<StatMeta> =
        ids.filter(::owns).chunked(60).flatMap { c ->
            get("/Users/${uid()}/Items?Recursive=true&Fields=$FIELDS,Genres&Ids=${c.joinToString(",")}").arr("Items").map { it.jsonObject }.map { o ->
                val s = song(o)
                StatMeta(
                    s.videoId, s.title, s.artist,
                    s.artists.map { it.name }.ifEmpty { listOf(s.artist) }.filter { it.isNotBlank() },
                    s.thumbnailUrl,
                    (o["Genres"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty(),
                )
            }
        }

    suspend fun songsByIds(ids: List<String>): List<Song> =
        ids.filter(::owns).chunked(60).flatMap { c -> items("Ids=${c.joinToString(",")}").map(::song) }

    suspend fun songById(itemId: String): Song = song(get("/Users/${uid()}/Items/$itemId"))

    suspend fun findArtistId(name: String): String? = runCatching {
        artistItems("SearchTerm=${enc(name)}&Limit=5").firstOrNull()?.let { browse(it).browseId }
    }.getOrNull()

    suspend fun setFavorite(itemId: String, favorite: Boolean) {
        val s = _session.value ?: error("Not signed in")
        withContext(Dispatchers.IO) {
            val url = "${s.server}/Users/${s.userId}/FavoriteItems/$itemId"
            val builder = Request.Builder().url(url).header("Authorization", authHeader(s.token))
            val request = if (favorite) builder.post(ByteArray(0).toRequestBody()) else builder.delete()
            http.newCall(request.build()).execute().use { res ->
                check(res.code in 200..204) { "Jellyfin: HTTP ${res.code}" }
            }
        }
        if (favorite) runCatching { onLiked?.invoke(itemId) }
    }

    /** Called after a song was liked, so the app can save it to the device when auto-download is on. */
    @Volatile var onLiked: ((String) -> Unit)? = null

    /** Marks a track as played, which is what makes it appear under History and Most played. */
    fun reportPlayed(itemId: String) {
        val s = _session.value ?: return
        if (!owns(itemId)) return
        Thread {
            runCatching {
                val request = Request.Builder().url("${s.server}/Users/${s.userId}/PlayedItems/$itemId")
                    .header("Authorization", authHeader(s.token))
                    .post(ByteArray(0).toRequestBody()).build()
                http.newCall(request).execute().close()
            }
        }.apply { isDaemon = true }.start()
    }

    // ---- server info (settings page) ---------------------------------------------------------

    data class ServerOverview(
        val name: String,
        val version: String,
        val pingMs: Long,
        val songs: Int?,
        val albums: Int?,
        val artists: Int?,
    )

    suspend fun serverOverview(): ServerOverview {
        val s = _session.value ?: error("Not signed in to Jellyfin")
        val started = System.nanoTime()
        val info = withContext(Dispatchers.IO) {
            val request = Request.Builder().url("${s.server}/System/Info/Public").build()
            http.newCall(request).execute().use { res ->
                check(res.code == 200) { "Jellyfin: HTTP ${res.code}" }
                json.parseToJsonElement(res.body.string()).jsonObject
            }
        }
        val ping = (System.nanoTime() - started) / 1_000_000
        val counts = runCatching { get("/Items/Counts?UserId=${uid()}") }.getOrNull()
        return ServerOverview(
            name = info.str("ServerName") ?: "Jellyfin",
            version = info.str("Version") ?: "?",
            pingMs = ping,
            songs = counts?.str("SongCount")?.toIntOrNull(),
            albums = counts?.str("AlbumCount")?.toIntOrNull(),
            artists = counts?.str("ArtistCount")?.toIntOrNull(),
        )
    }

    /** Asks the server to look for new files. Jellyfin only lets administrators do this. */
    suspend fun scanServerLibrary() {
        val s = _session.value ?: error("Not signed in to Jellyfin")
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url("${s.server}/Library/Refresh")
                .header("Authorization", authHeader(s.token))
                .post(ByteArray(0).toRequestBody()).build()
            http.newCall(request).execute().use { res ->
                when (res.code) {
                    in 200..204 -> Unit
                    401, 403 -> error("Only a Jellyfin administrator can scan the server library")
                    else -> error("Jellyfin: HTTP ${res.code}")
                }
            }
        }
    }

    // ---- downloads -------------------------------------------------------------------------

    /** What the server says about the original file of one track. */
    data class SourceInfo(
        val codec: String,
        val bitDepth: Int?,
        val sampleRate: Int?,
        val bitrateKbps: Int?,
        val durationSec: Double?,
    ) {
        val lossless: Boolean get() = codec.lowercase() in LOSSLESS_CODECS || codec.lowercase().startsWith("pcm")
    }

    /** One way of fetching a track, tried in order until one of them answers with audio. */
    data class DownloadCandidate(
        val url: String,
        val label: String,
        /** Set when the server re-encodes to FLAC: its streamed header has no length, which [flacTotalSamples] fills in. */
        val flacSampleRate: Int? = null,
        val durationSec: Double? = null,
    ) {
        val flacTotalSamples: Long?
            get() = if (flacSampleRate != null && durationSec != null) Math.round(durationSec * flacSampleRate) else null
    }

    enum class DownloadMode { ORIGINAL, CD_FLAC, OPUS }

    private val LOSSLESS_CODECS = setOf("flac", "alac", "wav", "wavpack", "ape", "aiff", "dsd", "dsf", "tta", "truehd")

    suspend fun sourceInfo(itemId: String): SourceInfo {
        val o = get("/Users/${uid()}/Items/$itemId")
        val source = o.arr("MediaSources").firstOrNull()?.jsonObject
        val stream = source?.arr("MediaStreams")?.map { it.jsonObject }?.firstOrNull { it.str("Type") == "Audio" }
        return SourceInfo(
            codec = stream.str("Codec") ?: source.str("Container") ?: "",
            bitDepth = stream.str("BitDepth")?.toIntOrNull(),
            sampleRate = stream.str("SampleRate")?.toIntOrNull(),
            bitrateKbps = (stream.str("BitRate") ?: source.str("Bitrate"))?.toLongOrNull()?.let { (it / 1000).toInt() },
            durationSec = (source.str("RunTimeTicks") ?: o.str("RunTimeTicks"))?.toLongOrNull()?.let { it / 10_000_000.0 },
        )
    }

    /**
     * The URLs to try for [itemId], best first. The last one is always the untouched original, so a
     * server that cannot transcode still gives a download.
     *
     *  - [DownloadMode.ORIGINAL]: the file as it is.
     *  - [DownloadMode.CD_FLAC]: hi-res lossless (more than 16 bit or above 48 kHz) becomes 16-bit
     *    FLAC at 44.1 or 48 kHz — bit-exact for a CD, inaudible against the master. Anything else is
     *    kept as it is, because re-encoding it can only lose quality and gains nothing.
     *  - [DownloadMode.OPUS]: lossless, and lossy above 200 kbps, becomes Opus at 160 kbps.
     */
    suspend fun downloadCandidates(itemId: String, mode: DownloadMode): List<DownloadCandidate> {
        val s = _session.value ?: error("Not signed in to Jellyfin")
        val original = DownloadCandidate(downloadUrl(itemId) ?: error("Not signed in to Jellyfin"), "original file")
        if (mode == DownloadMode.ORIGINAL) return listOf(original)
        val info = runCatching { sourceInfo(itemId) }.getOrNull() ?: return listOf(original)
        val base = "${s.server}/Audio/$itemId/stream?deviceId=${enc(deviceId)}&api_key=${s.token}"
        return when (mode) {
            DownloadMode.CD_FLAC -> {
                val hiRes = info.lossless && ((info.bitDepth ?: 0) > 16 || (info.sampleRate ?: 0) > 48_000)
                if (!hiRes) return listOf(original)
                val rate = if ((info.sampleRate ?: 44_100) % 44_100 == 0) 44_100 else 48_000
                listOf(
                    DownloadCandidate(
                        "$base&audioCodec=flac&container=flac&maxAudioBitDepth=16&audioSampleRate=$rate",
                        "FLAC 16-bit/${rate / 1000.0} kHz", flacSampleRate = rate, durationSec = info.durationSec,
                    ),
                    original,
                )
            }
            DownloadMode.OPUS -> {
                val worthIt = info.lossless || (info.bitrateKbps ?: 0) > 200
                if (!worthIt) return listOf(original)
                listOf(
                    DownloadCandidate("$base&audioCodec=opus&container=ogg&audioBitRate=160000", "Opus 160 kbps"),
                    DownloadCandidate("$base&audioCodec=opus&container=opus&audioBitRate=160000", "Opus 160 kbps"),
                    original,
                )
            }
            DownloadMode.ORIGINAL -> listOf(original)
        }
    }

    /** The cover exactly as stored on the server: not resized, not re-encoded. Blocking; call off the main thread. */
    fun originalCover(song: Song): Pair<ByteArray, String>? {
        val s = _session.value ?: return null
        val ids = listOfNotNull(song.albumId?.removePrefix(ALBUM), song.videoId).distinct()
        for (id in ids) {
            val request = Request.Builder().url("${s.server}/Items/$id/Images/Primary")
                .header("Authorization", authHeader(s.token)).build()
            val got = runCatching {
                http.newCall(request).execute().use { res ->
                    if (res.code != 200) return@use null
                    val mime = res.header("Content-Type")?.substringBefore(';')?.trim() ?: "image/jpeg"
                    val bytes = res.body.bytes()
                    if (bytes.isEmpty() || bytes.size > 16 * 1024 * 1024) null else bytes to mime
                }
            }.getOrNull()
            if (got != null) return got
        }
        return null
    }

    // ---- plumbing --------------------------------------------------------------------------

    private suspend fun shelf(title: String, query: String, cacheKey: String? = null): HomeShelf? =
        items(query, cacheKey).takeIf { it.isNotEmpty() }?.let { list -> HomeShelf(title, list.map { card(browse(it)) }) }

    /**
     * With a [cacheKey] the answer is also kept on the device, and when the server cannot be
     * reached the last kept answer is returned instead, so the library opens offline.
     */
    private suspend fun items(query: String, cacheKey: String? = null): List<JsonObject> {
        val path = "/Users/${uid()}/Items?Recursive=true&Fields=$FIELDS&$query"
        if (cacheKey == null) return get(path).arr("Items").map { it.jsonObject }
        val key = "${uid()}_$cacheKey"
        return try {
            val list = get(path).arr("Items").map { it.jsonObject }
            runCatching { store?.saveCache(key, JsonArray(list).toString()) }
            list
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (_session.value == null) throw e
            val kept = runCatching { store?.loadCache(key) }.getOrNull() ?: throw e
            json.parseToJsonElement(kept).jsonArray.map { it.jsonObject }
        }
    }

    private suspend fun artistItems(query: String): List<JsonObject> =
        get("/Artists/AlbumArtists?userId=${uid()}&Fields=$FIELDS&$query").arr("Items").map { it.jsonObject }

    private suspend fun get(path: String): JsonObject = withContext(Dispatchers.IO) {
        val s = _session.value ?: error("Not signed in to Jellyfin")
        val request = Request.Builder().url((s.server + path).toHttpUrl())
            .header("Authorization", authHeader(s.token)).build()
        http.newCall(request).execute().use { res ->
            if (res.code == 401) { logout(); error("Session expired, sign in again") }
            check(res.code == 200) { "Jellyfin: HTTP ${res.code}" }
            json.parseToJsonElement(res.body.string()).jsonObject
        }
    }

    private fun uid() = _session.value?.userId ?: error("Not signed in to Jellyfin")

    private fun authHeader(token: String?) =
        "MediaBrowser Client=\"JellyChord\", Device=\"$deviceName\", DeviceId=\"$deviceId\", Version=\"0.1\"" +
            if (token == null) "" else ", Token=\"$token\""

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8")

    private fun quote(v: String): String = buildString {
        append('"')
        for (c in v) when {
            c == '"' || c == '\\' -> append('\\').append(c)
            c < ' ' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }

    private fun rawId(browseId: String) =
        browseId.removePrefix(ALBUM).removePrefix(PLAYLIST).removePrefix(ARTIST)

    private fun JsonObject?.str(key: String): String? =
        this?.get(key)?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull

    private fun JsonObject.arr(key: String): JsonArray = this[key]?.jsonArray ?: JsonArray(emptyList())

    private fun primaryTag(o: JsonObject): String? = o["ImageTags"]?.jsonObject?.str("Primary")

    private fun song(o: JsonObject): Song {
        val id = o.str("Id").orEmpty()
        val artists = o.arr("ArtistItems").map { it.jsonObject }
            .mapNotNull { a -> a.str("Name")?.let { ArtistRef(it, a.str("Id")?.let { aid -> ARTIST + aid }) } }
            .flatMap(::splitCredit)
        val albumId = o.str("AlbumId")
        val thumb = imageUrl(id, primaryTag(o)) ?: imageUrl(albumId, o.str("AlbumPrimaryImageTag"))
        val seconds = o.str("RunTimeTicks")?.toLongOrNull()?.div(10_000_000)
        return Song(
            videoId = id,
            title = o.str("Name") ?: "?",
            artist = artists.joinToString(", ") { it.name }.ifEmpty { o.str("AlbumArtist") ?: "?" },
            thumbnailUrl = thumb,
            durationText = seconds?.let { "%d:%02d".format(it / 60, it % 60) },
            artistId = artists.firstOrNull()?.browseId,
            artists = artists,
            albumId = albumId?.let { ALBUM + it },
            albumName = o.str("Album"),
        )
    }

    /**
     * A tag like "Kanye West, Ty Dolla $ign" is one artist to Jellyfin but two people. Split it so each
     * name opens its own page (the page id is looked up by name when the id is null). Names that
     * start with "The " after a comma ("Tyler, The Creator") are left whole.
     */
    private fun splitCredit(a: ArtistRef): List<ArtistRef> {
        val parts = a.name.split(CREDIT_SPLIT).map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size < 2 || parts.drop(1).any { it.startsWith("The ", ignoreCase = true) }) return listOf(a)
        return parts.map { ArtistRef(it, null) }
    }

    private val CREDIT_SPLIT = Regex("""\s*(?:,|&|;|\bfeat\.?|\bft\.?)\s+""", RegexOption.IGNORE_CASE)

    private fun songCard(o: JsonObject): ShelfItem {
        val s = song(o)
        return ShelfItem(s.title, s.artist, s.thumbnailUrl, videoId = s.videoId, browseId = null)
    }

    private fun browse(o: JsonObject): BrowseItem {
        val id = o.str("Id").orEmpty()
        val (prefix, kind) = when (o.str("Type")) {
            "MusicAlbum" -> ALBUM to BrowseType.ALBUM
            "Playlist" -> PLAYLIST to BrowseType.PLAYLIST
            else -> ARTIST to BrowseType.ARTIST
        }
        val subtitle = when (kind) {
            BrowseType.ALBUM -> listOfNotNull(o.str("AlbumArtist"), o.str("ProductionYear")).joinToString(" • ")
            BrowseType.PLAYLIST -> "Playlist"
            else -> "Artist"
        }
        return BrowseItem(prefix + id, o.str("Name") ?: "?", subtitle, imageUrl(id, primaryTag(o)), kind)
    }

    private fun card(b: BrowseItem) =
        ShelfItem(b.title, b.subtitle, b.thumbnailUrl, videoId = null, browseId = b.browseId)
}
