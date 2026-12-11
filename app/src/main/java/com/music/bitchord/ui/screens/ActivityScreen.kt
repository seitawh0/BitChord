package com.music.bitchord.ui.screens

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.music.bitchord.data.YtMusicRepository
import com.music.bitchord.data.model.ArtistRef
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.jellyfin.JellyfinBackend
import com.music.bitchord.data.sync.JellySync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

private enum class Range(val label: String, val days: Long?) {
    ALL("All time", null), YEAR("Year", 365), MONTH("Month", 30), WEEKS4("4 weeks", 28), WEEK("Week", 7),
}

private class Meta(val id: String, val title: String, val artist: String, val artists: List<String>, val thumb: String?, val genres: List<String>)

private class Stats(
    val hours: Double,
    val plays: Int,
    val songs: Int,
    val artists: Int,
    val streak: Int,
    val longestDay: Pair<LocalDate, Double>?,
    val topArtists: List<Triple<String, Int, Double>>,
    val topSongs: List<Triple<Meta, Int, Double>>,
    val byWeekday: DoubleArray,
    val genres: List<Pair<String, Double>>,
)

// ---- on-disk cache, so the screen works with no server ------------------------------------------

private class Cache(ctx: Context) {
    private val file = File(ctx.filesDir, "activity-cache.json")
    val meta = HashMap<String, Meta>()
    val photos = HashMap<String, String>()
    val genres = HashMap<String, List<String>>()

    init {
        runCatching {
            val o = JSONObject(file.readText())
            o.optJSONObject("meta")?.let { m ->
                m.keys().forEach { k ->
                    val j = m.getJSONObject(k)
                    meta[k] = Meta(k, j.getString("t"), j.getString("a"), j.getJSONArray("as").strs(), j.optString("th").ifEmpty { null }, j.getJSONArray("g").strs())
                }
            }
            o.optJSONObject("photos")?.let { p -> p.keys().forEach { photos[it] = p.getString(it) } }
            o.optJSONObject("genres")?.let { g -> g.keys().forEach { k -> genres[k] = g.getJSONArray(k).strs() } }
        }
    }

    fun save() = runCatching {
        val m = JSONObject()
        meta.forEach { (k, v) ->
            m.put(k, JSONObject().put("t", v.title).put("a", v.artist).put("as", JSONArray(v.artists)).put("th", v.thumb ?: "").put("g", JSONArray(v.genres)))
        }
        val p = JSONObject(); photos.forEach { (k, v) -> p.put(k, v) }
        val g = JSONObject(); genres.forEach { (k, v) -> g.put(k, JSONArray(v)) }
        file.writeText(JSONObject().put("meta", m).put("photos", p).put("genres", g).toString())
    }

    private fun JSONArray.strs() = (0 until length()).map { getString(it) }
}

private fun compute(events: List<JellySync.Ev>, meta: Map<String, Meta>, artistGenres: Map<String, List<String>>, range: Range, zone: ZoneId): Stats {
    val now = System.currentTimeMillis()
    val from = range.days?.let { now - it * 86_400_000L } ?: 0L
    val inRange = events.filter { it.t >= from }

    val days = events.map { Instant.ofEpochMilli(it.t).atZone(zone).toLocalDate() }.toSet()
    var d = LocalDate.now(zone)
    if (d !in days) d = d.minusDays(1)
    var streak = 0
    while (d in days) { streak++; d = d.minusDays(1) }

    val perDay = HashMap<LocalDate, Long>()
    val perArtist = HashMap<String, Pair<Int, Long>>()
    val perSong = HashMap<String, Pair<Int, Long>>()
    val perGenre = HashMap<String, Long>()
    val wd = DoubleArray(7)
    var total = 0L
    for (e in inRange) {
        total += e.n
        val t = Instant.ofEpochMilli(e.t).atZone(zone)
        perDay.merge(t.toLocalDate(), e.n, Long::plus)
        wd[t.dayOfWeek.value - 1] += e.n / 3_600_000.0
        perSong.merge(e.a, 1 to e.n) { a, b -> (a.first + b.first) to (a.second + b.second) }
        meta[e.a]?.let { m ->
            m.artists.forEach { perArtist.merge(it, 1 to e.n) { a, b -> (a.first + b.first) to (a.second + b.second) } }
            (m.artists.firstOrNull()?.let { artistGenres[it] }?.takeIf { it.isNotEmpty() } ?: m.genres)
                .forEach { perGenre.merge(it, e.n, Long::plus) }
        }
    }
    return Stats(
        hours = total / 3_600_000.0,
        plays = inRange.size,
        songs = perSong.size,
        artists = perArtist.size,
        streak = streak,
        longestDay = perDay.maxByOrNull { it.value }?.let { it.key to it.value / 3_600_000.0 },
        topArtists = perArtist.entries.sortedByDescending { it.value.first }.take(10).map { Triple(it.key, it.value.first, it.value.second / 3_600_000.0) },
        topSongs = perSong.entries.sortedByDescending { it.value.first }
            .mapNotNull { (id, v) -> meta[id]?.let { Triple(it, v.first, v.second / 3_600_000.0) } }.take(10),
        byWeekday = wd,
        genres = perGenre.entries.sortedByDescending { it.value }.take(10).map { it.key to it.value / 3_600_000.0 },
    )
}

/** Genre tags for an artist from MusicBrainz (YouTube Music exposes no genres). Null on network error, empty if unknown. */
private fun fetchArtistGenres(name: String): List<String>? = runCatching {
    val q = URLEncoder.encode("artist:\"$name\"", "UTF-8")
    val c = URL("https://musicbrainz.org/ws/2/artist/?query=$q&fmt=json&limit=1").openConnection() as HttpURLConnection
    c.setRequestProperty("User-Agent", "JellyChord/0.0.9 (personal music app)")
    c.connectTimeout = 8000; c.readTimeout = 8000
    val arr = JSONObject(c.inputStream.bufferedReader().readText()).getJSONArray("artists")
    if (arr.length() == 0 || arr.getJSONObject(0).optInt("score") < 90) return@runCatching emptyList<String>()
    val tags = arr.getJSONObject(0).optJSONArray("tags") ?: return@runCatching emptyList<String>()
    (0 until tags.length()).map { tags.getJSONObject(it) }
        .sortedByDescending { it.optInt("count") }.take(2)
        .map { t -> t.getString("name").split(" ", "-").joinToString(" ") { w -> w.replaceFirstChar { it.uppercase() } } }
}.getOrNull()

private fun hoursText(h: Double): String = if (h < 1) "${(h * 60).toInt()} min" else "%.1f h".format(h)
private fun playsText(n: Int) = if (n == 1) "1 play" else "$n plays"

@Composable
fun ActivityScreen(
    contentPadding: PaddingValues,
    onPlaySongs: (List<Song>, Int) -> Unit = { _, _ -> },
    onOpenArtist: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val cache = remember { Cache(ctx) }
    var range by remember { mutableStateOf(Range.ALL) }
    var events by remember { mutableStateOf<List<JellySync.Ev>?>(null) }
    var meta by remember { mutableStateOf<Map<String, Meta>>(cache.meta.toMap()) }
    var photos by remember { mutableStateOf<Map<String, String>>(cache.photos.toMap()) }
    var artistGenres by remember { mutableStateOf<Map<String, List<String>>>(cache.genres.toMap()) }
    val zone = remember { ZoneId.systemDefault() }

    suspend fun loadEvents() = withContext(Dispatchers.IO) { runCatching { JellySync.playEvents() }.getOrDefault(emptyList()) }

    LaunchedEffect(Unit) {
        // 1. Everything stored on this phone, shown at once (works offline).
        events = loadEvents()
        // 2. Other devices' logs, when the server is reachable.
        withContext(Dispatchers.IO) { runCatching { JellySync.sync() } }
        val all = loadEvents()
        events = all
        // 3. Track details we have not cached yet.
        val missing = all.map { it.a }.distinct().filter { it !in cache.meta }
        if (missing.isNotEmpty()) {
            val got = withContext(Dispatchers.IO) { runCatching { JellyfinBackend.statsMeta(missing) }.getOrDefault(emptyList()) }
            got.forEach { cache.meta[it.id] = Meta(it.id, it.title, it.artist, it.artists, it.thumb, it.genres) }
            if (got.isNotEmpty()) { withContext(Dispatchers.IO) { cache.save() }; meta = cache.meta.toMap() }
        }
    }

    val ev = events
    if (ev == null) {
        Box(modifier.fillMaxSize().padding(contentPadding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    val stats = remember(ev, meta, artistGenres, range) { compute(ev, meta, artistGenres, range, zone) }

    // Artist pictures from YouTube Music, fetched once per name and kept.
    LaunchedEffect(stats.topArtists.map { it.first }) {
        var changed = false
        for ((name, _, _) in stats.topArtists) {
            if (name in cache.photos) continue
            val url = withContext(Dispatchers.IO) { YtMusicRepository.artistPhoto(name) } ?: continue
            cache.photos[name] = url; changed = true
            photos = cache.photos.toMap()
        }
        if (changed) withContext(Dispatchers.IO) { cache.save() }
    }

    // Genres per artist, filled in slowly (MusicBrainz allows one request a second) and kept.
    LaunchedEffect(ev, meta) {
        val plays = HashMap<String, Int>()
        ev.forEach { e -> meta[e.a]?.artists?.firstOrNull()?.let { plays.merge(it, 1, Int::plus) } }
        val todo = plays.entries.sortedByDescending { it.value }.map { it.key }.filter { it !in cache.genres }.take(40)
        var changed = false
        for (name in todo) {
            val g = withContext(Dispatchers.IO) { fetchArtistGenres(name) }
            if (g != null) { cache.genres[name] = g; changed = true; artistGenres = cache.genres.toMap() }
            delay(1100)
        }
        if (changed) withContext(Dispatchers.IO) { cache.save() }
    }

    val totalHours = remember(ev) { ev.sumOf { it.n } / 3_600_000.0 }
    val totalSongs = remember(ev) { ev.map { it.a }.toSet().size }
    val totalArtists = remember(ev, meta) { ev.flatMap { e -> meta[e.a]?.artists.orEmpty() }.toSet().size }

    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
        LazyColumn(modifier.fillMaxSize(), contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            item { Box(Modifier.height(8.dp)) }
            item {
                LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(Range.entries.toList()) { r ->
                        FilterChip(selected = r == range, onClick = { range = r }, label = { Text(r.label) })
                    }
                }
            }
            if (ev.isEmpty()) {
                item {
                    Text(
                        "No listening recorded yet. Play something from Jellyfin; plays made offline are saved and uploaded at the next sync.",
                        Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                return@LazyColumn
            }

            // 1. Tiles: total listened first and biggest.
            item {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(MaterialTheme.colorScheme.primaryContainer).padding(22.dp),
                    ) {
                        Text("Total listened", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onPrimaryContainer)
                        Text(hoursText(stats.hours), style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.ExtraBold, color = MaterialTheme.colorScheme.onPrimaryContainer)
                        Text(playsText(stats.plays), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Tile("Streak", "${stats.streak} days", Modifier.weight(1f))
                        Tile("Different songs", "${stats.songs}", Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Tile("Different artists", "${stats.artists}", Modifier.weight(1f))
                        Tile(
                            "Longest day",
                            stats.longestDay?.let { (day, h) -> "${hoursText(h)} · ${day.dayOfMonth} ${day.month.getDisplayName(TextStyle.SHORT, Locale.getDefault())}" } ?: "-",
                            Modifier.weight(1f),
                        )
                    }
                }
            }

            // 2. Charts (tap a bar for its value).
            item { SectionTitle("Your week") }
            item {
                val labels = (1..7).map { java.time.DayOfWeek.of(it).getDisplayName(TextStyle.NARROW, Locale.getDefault()) }
                val names = (1..7).map { java.time.DayOfWeek.of(it).getDisplayName(TextStyle.FULL, Locale.getDefault()) }
                Bars(stats.byWeekday, labels) { i, v -> "${names[i]}: ${hoursText(v)}" }
            }
            item { SectionTitle("Genres") }
            item {
                if (stats.genres.isEmpty()) Hint("Genres are being looked up, this takes a minute the first time.")
                else Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val sum = stats.genres.sumOf { it.second }.coerceAtLeast(0.0001)
                    stats.genres.forEach { (name, h) -> GenreRow(name, h, sum) }
                }
            }

            // 3. Milestones.
            item { SectionTitle("Milestones") }
            item {
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Milestone("Songs played", totalSongs.toDouble(), listOf(100, 500, 1_000, 5_000, 10_000, 50_000, 100_000))
                    Milestone("Artists", totalArtists.toDouble(), listOf(10, 50, 100, 500, 1_000, 5_000, 10_000, 50_000))
                    Milestone("Hours listened", totalHours, listOf(10, 50, 100, 500, 1_000, 5_000, 10_000, 50_000, 100_000))
                }
            }

            // 4. Top artists, horizontal, with pictures and the play count in the corner.
            item { SectionTitle("Top artists") }
            item {
                if (stats.topArtists.isEmpty()) Hint("Loading artists…")
                else LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    items(stats.topArtists.size) { i ->
                        val (name, plays, _) = stats.topArtists[i]
                        ArtistCard(i + 1, name, photos[name], plays) { onOpenArtist(name) }
                    }
                }
            }

            // 5. Top songs, vertical, last.
            item { SectionTitle("Top songs") }
            if (stats.topSongs.isEmpty()) item { Hint("Loading songs…") }
            items(stats.topSongs.size) { i ->
                val (s, plays, _) = stats.topSongs[i]
                SongLine(i + 1, s, plays) {
                    val queue = stats.topSongs.map { (m, _, _) ->
                        Song(videoId = m.id, title = m.title, artist = m.artist, thumbnailUrl = m.thumb, artists = m.artists.map { ArtistRef(it) })
                    }
                    onPlaySongs(queue, i)
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) =
    Text(text, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onBackground)

@Composable
private fun Hint(text: String) =
    Text(text, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)

@Composable
private fun Tile(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier.clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(16.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ArtistCard(rank: Int, name: String, photo: String?, plays: Int, onClick: () -> Unit) {
    Column(Modifier.width(104.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(104.dp)) {
            Box(Modifier.fillMaxSize().clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
                if (photo != null) AsyncImage(model = photo, contentDescription = name, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                else Text(name.take(1).uppercase(), style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Box(
                Modifier.align(Alignment.TopStart).size(28.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary),
                contentAlignment = Alignment.Center,
            ) { Text("$rank", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimary) }
            Text(
                playsText(plays),
                Modifier.align(Alignment.BottomEnd).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.primary).padding(horizontal = 7.dp, vertical = 2.dp),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onPrimary, maxLines = 1,
            )
        }
        Box(Modifier.height(6.dp))
        Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onBackground)
    }
}

@Composable
private fun SongLine(rank: Int, s: Meta, plays: Int, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("$rank", Modifier.width(28.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        AsyncImage(model = s.thumb, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(48.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh))
        Box(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(s.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onBackground)
            Text(s.artist, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(playsText(plays), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun Milestone(label: String, value: Double, ladder: List<Int>) {
    val target = ladder.firstOrNull { it > value } ?: ladder.last()
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onBackground)
            Text("${value.toLong()} / $target", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box(Modifier.height(6.dp))
        LinearProgressIndicator(progress = { (value / target).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)))
    }
}

/** Vertical bars; tapping one shows its value above the chart. */
@Composable
private fun Bars(values: DoubleArray, labels: List<String>, describe: (Int, Double) -> String) {
    var sel by remember { mutableIntStateOf(-1) }
    val max = (values.maxOrNull() ?: 0.0).coerceAtLeast(0.0001)
    Column(Modifier.padding(horizontal = 16.dp)) {
        Text(
            if (sel in values.indices) describe(sel, values[sel]) else "Tap a bar",
            style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth().height(130.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.Bottom) {
            values.forEachIndexed { i, v ->
                Column(
                    Modifier.weight(1f).fillMaxHeight().clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { sel = if (sel == i) -1 else i },
                    verticalArrangement = Arrangement.Bottom, horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        Modifier.fillMaxWidth().height((100 * (v / max)).dp.coerceAtLeast(3.dp))
                            .clip(RoundedCornerShape(topStart = 6.dp, topEnd = 6.dp))
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = if (sel == -1 || sel == i) 1f else 0.35f)),
                    )
                    Text(labels.getOrElse(i) { "" }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
            }
        }
    }
}

/** One genre, drawn like a milestone: label, share of listening time, progress bar. */
@Composable
private fun GenreRow(name: String, hours: Double, sum: Double) {
    val share = (hours / sum).toFloat().coerceIn(0f, 1f)
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(name, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onBackground)
            Text("${hoursText(hours)} · ${(share * 100).toInt()}%", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box(Modifier.height(6.dp))
        LinearProgressIndicator(progress = { share }, modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)))
    }
}
