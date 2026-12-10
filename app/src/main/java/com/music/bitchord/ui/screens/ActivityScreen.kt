package com.music.bitchord.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.music.bitchord.data.jellyfin.JellyfinBackend
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.sync.JellySync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

private enum class Range(val label: String, val days: Long?) {
    ALL("All time", null), YEAR("Year", 365), MONTH("Month", 30), WEEKS4("4 weeks", 28), WEEK("Week", 7),
}

private class Stats(
    val hours: Double,
    val songs: Int,
    val artists: Int,
    val streak: Int,
    val longestDay: Pair<LocalDate, Double>?,
    val topArtists: List<Pair<String, Double>>,
    val topSongs: List<Triple<Song, Int, Double>>,
    val byWeekday: DoubleArray,
    val byHour: DoubleArray,
)

private fun artistNames(s: Song): List<String> =
    s.artists.map { it.name }.ifEmpty { listOf(s.artist) }.filter { it.isNotBlank() }

private fun compute(events: List<JellySync.Ev>, meta: Map<String, Song>, range: Range, zone: ZoneId): Stats {
    val now = System.currentTimeMillis()
    val from = range.days?.let { now - it * 86_400_000L } ?: 0L
    val inRange = events.filter { it.t >= from }

    // Streak counts from all history, ending today or yesterday.
    val days = events.map { Instant.ofEpochMilli(it.t).atZone(zone).toLocalDate() }.toSet()
    var d = LocalDate.now(zone)
    if (d !in days) d = d.minusDays(1)
    var streak = 0
    while (d in days) { streak++; d = d.minusDays(1) }

    val perDay = HashMap<LocalDate, Long>()
    val perArtist = HashMap<String, Long>()
    val perSong = HashMap<String, Pair<Int, Long>>()
    val wd = DoubleArray(7); val hr = DoubleArray(24)
    var total = 0L
    for (e in inRange) {
        total += e.n
        val t = Instant.ofEpochMilli(e.t).atZone(zone)
        perDay.merge(t.toLocalDate(), e.n, Long::plus)
        wd[t.dayOfWeek.value - 1] += e.n / 3_600_000.0
        hr[t.hour] += e.n / 3_600_000.0
        perSong.merge(e.a, 1 to e.n) { a, b -> (a.first + b.first) to (a.second + b.second) }
        meta[e.a]?.let { s -> artistNames(s).forEach { perArtist.merge(it, e.n, Long::plus) } }
    }
    return Stats(
        hours = total / 3_600_000.0,
        songs = perSong.size,
        artists = perArtist.size,
        streak = streak,
        longestDay = perDay.maxByOrNull { it.value }?.let { it.key to it.value / 3_600_000.0 },
        topArtists = perArtist.entries.sortedByDescending { it.value }.take(10).map { it.key to it.value / 3_600_000.0 },
        topSongs = perSong.entries.sortedByDescending { it.value.first }
            .mapNotNull { (id, v) -> meta[id]?.let { Triple(it, v.first, v.second / 3_600_000.0) } }.take(10),
        byWeekday = wd,
        byHour = hr,
    )
}

private fun hoursText(h: Double): String = if (h < 1) "${(h * 60).toInt()} min" else "%.1f h".format(h)

@Composable
fun ActivityScreen(contentPadding: PaddingValues, modifier: Modifier = Modifier) {
    var range by remember { mutableStateOf(Range.ALL) }
    var events by remember { mutableStateOf<List<JellySync.Ev>?>(null) }
    var meta by remember { mutableStateOf<Map<String, Song>>(emptyMap()) }
    val zone = remember { ZoneId.systemDefault() }

    LaunchedEffect(Unit) {
        events = withContext(Dispatchers.IO) { runCatching { JellySync.playEvents() }.getOrDefault(emptyList()) }
        // Pull the other devices' logs, then refresh.
        withContext(Dispatchers.IO) { runCatching { JellySync.sync() } }
        val all = withContext(Dispatchers.IO) { runCatching { JellySync.playEvents() }.getOrDefault(emptyList()) }
        events = all
        val ids = all.map { it.a }.distinct()
        meta = runCatching { JellyfinBackend.songsByIds(ids) }.getOrDefault(emptyList()).associateBy { it.videoId }
    }

    val ev = events
    if (ev == null) {
        Box(modifier.fillMaxSize().padding(contentPadding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    val stats = remember(ev, meta, range) { compute(ev, meta, range, zone) }
    val totalHours = remember(ev) { ev.sumOf { it.n } / 3_600_000.0 }
    val totalSongs = remember(ev) { ev.map { it.a }.toSet().size }
    val totalArtists = remember(ev, meta) { ev.flatMap { e -> meta[e.a]?.let(::artistNames).orEmpty() }.toSet().size }

    CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
    LazyColumn(modifier.fillMaxSize(), contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { Box(Modifier.height(8.dp)) }
        item {
            LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(Range.entries.size) { i ->
                    val r = Range.entries[i]
                    FilterChip(selected = r == range, onClick = { range = r }, label = { Text(r.label) })
                }
            }
        }
        if (ev.isEmpty()) {
            item {
                Text(
                    "No listening recorded yet. Play something from Jellyfin and sync your devices with the local account.",
                    Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@LazyColumn
        }
        item {
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Tile("Streak", "${stats.streak} days", Modifier.weight(1f))
                    Tile("Listened", hoursText(stats.hours), Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Tile("Different songs", "${stats.songs}", Modifier.weight(1f))
                    Tile("Different artists", "${stats.artists}", Modifier.weight(1f))
                }
                stats.longestDay?.let { (day, h) ->
                    Tile("Longest day", "${hoursText(h)} · ${day.dayOfMonth} ${day.month.getDisplayName(TextStyle.SHORT, Locale.getDefault())} ${day.year}", Modifier.fillMaxWidth())
                }
            }
        }
        item { SectionTitle("Top artists") }
        if (stats.topArtists.isEmpty()) item { Hint("Loading artists…") }
        itemsIndexedRows(stats.topArtists.size) { i ->
            val (name, h) = stats.topArtists[i]
            RowLine("${i + 1}", null, name, null, hoursText(h))
        }
        item { SectionTitle("Top songs") }
        if (stats.topSongs.isEmpty()) item { Hint("Loading songs…") }
        itemsIndexedRows(stats.topSongs.size) { i ->
            val (s, plays, _) = stats.topSongs[i]
            RowLine("${i + 1}", s.thumbnailUrl, s.title, s.artist, if (plays == 1) "1 play" else "$plays plays")
        }
        item { SectionTitle("Milestones") }
        item {
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Milestone("Songs played", totalSongs.toDouble(), listOf(100, 500, 1_000, 5_000, 10_000, 50_000, 100_000))
                Milestone("Artists", totalArtists.toDouble(), listOf(10, 50, 100, 500, 1_000, 5_000, 10_000, 50_000))
                Milestone("Hours listened", totalHours, listOf(10, 50, 100, 500, 1_000, 5_000, 10_000, 50_000, 100_000))
            }
        }
        item { SectionTitle("Your week") }
        item {
            val labels = (1..7).map { java.time.DayOfWeek.of(it).getDisplayName(TextStyle.NARROW, Locale.getDefault()) }
            Bars(stats.byWeekday, labels)
        }
        item { SectionTitle("When you listen") }
        item {
            val labels = (0..23).map { if (it % 6 == 0) "$it" else "" }
            Bars(stats.byHour, labels)
        }
    }
    }
}

private fun androidx.compose.foundation.lazy.LazyListScope.itemsIndexedRows(count: Int, content: @Composable (Int) -> Unit) {
    items(count) { content(it) }
}

@Composable
private fun SectionTitle(text: String) =
    Text(text, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onBackground)

@Composable
private fun Hint(text: String) =
    Text(text, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)

@Composable
private fun Tile(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier.clip(RoundedCornerShape(18.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(16.dp),
    ) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun RowLine(rank: String, image: String?, title: String, subtitle: String?, trailing: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(rank, Modifier.size(28.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        if (image != null) {
            AsyncImage(
                model = image, contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)),
            )
            Box(Modifier.size(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onBackground)
            if (subtitle != null) Text(
                subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(trailing, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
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

@Composable
private fun Bars(values: DoubleArray, labels: List<String>) {
    val max = (values.maxOrNull() ?: 0.0).coerceAtLeast(0.0001)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(130.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.Bottom,
    ) {
        values.forEachIndexed { i, v ->
            Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.Bottom, horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.fillMaxWidth().weight(1f, fill = false).height((100 * (v / max)).dp.coerceAtLeast(2.dp))
                        .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)).background(MaterialTheme.colorScheme.primary),
                )
                Text(labels.getOrElse(i) { "" }, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}
