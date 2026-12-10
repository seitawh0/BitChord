package com.music.bitchord.sync

import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.music.bitchord.data.sync.JellySync
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.runtime.mutableIntStateOf
import com.music.bitchord.data.LocalMediaRepository
import com.music.bitchord.data.OfflinePlaylists
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom

/** Local account (token + name) and background sync for Android. Same token as on the PC = same account. */
object JellyAndroidSync {
    private const val PREFS = "jellychord_local_account"
    private var ctx: Context? = null
    private var started = false
    @Volatile var status: String = "Not synced yet"

    private fun prefs() = ctx!!.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    var token: String?
        get() = prefs().getString("token", null)
        set(v) { prefs().edit().putString("token", v?.trim()?.ifEmpty { null }).apply(); rev.intValue++ }
    var name: String
        get() = prefs().getString("name", "") ?: ""
        set(v) { prefs().edit().putString("name", v.trim()).apply(); JellySync.profileName(v.trim()); rev.intValue++ }

    /** Bumped on any change of token, name or sync status, so the UI redraws. */
    val rev = mutableIntStateOf(0)

    val hasAccount: Boolean get() = ctx != null && !token.isNullOrBlank()

    /** Forgets the local account on this device (the data on the server stays). */
    fun clear() {
        prefs().edit().clear().apply()
        runCatching { photoFile().delete() }
        photoVersion.intValue++
        status = "Not synced yet"
        rev.intValue++
    }

    /** Bumped when the profile photo changes, so the card redraws. */
    val photoVersion = mutableIntStateOf(0)
    private fun photoFile() = File(ctx!!.filesDir, "jellysync/photo.jpg")
    fun photo(): Bitmap? = runCatching { photoFile().takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.path) } }.getOrNull()

    /** Shrinks the picked image to 256 px JPEG, keeps it and queues it for the other devices. */
    fun setPhoto(uri: Uri) {
        runCatching {
            val src = ctx!!.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return
            val side = minOf(src.width, src.height)
            val sq = Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side)
            val bmp = Bitmap.createScaledBitmap(sq, 256, 256, true)
            val out = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 82, it) }.toByteArray()
            photoFile().apply { parentFile?.mkdirs() }.writeBytes(out)
            JellySync.setPhoto(out)
            photoVersion.intValue++
        }
        Thread { syncNow() }.start()
    }

    @Volatile private var applying = false

    /** Applies the merged local favourites (BitChord's own Liked list of device files) to this device. */
    private fun applyLocalLikes(state: Map<String, JellySync.LikeRec>) {
        val theirs = state.filterValues { it.fromOtherDevice }
        if (theirs.isEmpty()) return
        val c = ctx ?: return
        val songs = kotlinx.coroutines.runBlocking {
            runCatching { LocalMediaRepository.getLocalMusic(c) + LocalMediaRepository.getDownloadedSongs(c) }.getOrDefault(emptyList())
        }
        applying = true
        try {
            for (song in songs) {
                val rec = theirs[JellySync.likeKey(song.title, song.artist)] ?: continue
                if (song.localUri != null && OfflinePlaylists.isLiked(song) != rec.liked) OfflinePlaylists.toggleLike(song)
            }
        } finally { applying = false }
    }

    fun newToken(): String {
        val b = ByteArray(16).also { SecureRandom().nextBytes(it) }
        return "jc_" + b.joinToString("") { "%02x".format(it) }
    }

    /**
     * Call once from BitChordApplication.onCreate. [session] returns the current Jellyfin session
     * (server, userId, token) or null when signed out.
     */
    @Synchronized
    fun start(context: Context, version: String = "0.0.8.2", session: () -> JellySync.Session?) {
        if (started) return
        started = true
        ctx = context.applicationContext
        JellySync.init(
            dir = File(ctx!!.filesDir, "jellysync"), deviceName = Build.MODEL ?: "Android", appVersion = version,
            token = { token }, session = session,
            onProfileName = { prefs().edit().putString("name", it).apply(); rev.intValue++ },
        )
        OfflinePlaylists.likeListener = { song, liked ->
            if (!applying) JellySync.localLike(JellySync.likeKey(song.title, song.artist), liked)
        }
        JellySync.onLocalLikes = { applyLocalLikes(it) }
        JellySync.onPhoto = { bytes ->
            runCatching { photoFile().apply { parentFile?.mkdirs() }.writeBytes(bytes); photoVersion.intValue++ }
        }
        Thread {
            while (true) { syncNow(); Thread.sleep(120_000) }
        }.apply { isDaemon = true; name = "jellysync" }.start()
    }

    fun syncNow() {
        val r = JellySync.sync()
        status = if (r.ok) "Synced" + if (r.newEvents > 0) " (+${r.newEvents})" else "" else r.message
        rev.intValue++
    }

    /** Hook for PlaybackTracker: a track became audible. */
    fun played(itemId: String) { if (started) JellySync.playStarted(itemId) }
    /** Hook for pause/stop. */
    fun stopped(maxMs: Long? = null) { if (started) JellySync.playStopped(maxMs) }
}

/** Settings block for the local account; drop it into any settings screen. */
@Composable
fun JellyLocalAccountCard(modifier: Modifier = Modifier) {
    LocalContext.current
    var token by remember { mutableStateOf(JellyAndroidSync.token.orEmpty()) }
    var name by remember { mutableStateOf(JellyAndroidSync.name) }
    var status by remember { mutableStateOf(JellyAndroidSync.status) }
    Column(modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("Local account", style = MaterialTheme.typography.titleMedium)
        val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri -> uri?.let { JellyAndroidSync.setPhoto(it) } }
        val photo = remember(JellyAndroidSync.photoVersion.intValue) { JellyAndroidSync.photo() }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (photo != null) Image(photo.asImageBitmap(), null, Modifier.size(64.dp).clip(CircleShape), contentScale = ContentScale.Crop)
            OutlinedButton(onClick = { pick.launch("image/*") }) { Text(if (photo == null) "Add profile photo" else "Change photo") }
        }
        Text(
            "Create a token here or paste the token from the PC app (Settings, Account). Devices with the same token share plays and playlists.",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(token, { token = it }, label = { Text("Token") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                JellyAndroidSync.token = token
                JellyAndroidSync.name = name
                Thread { JellyAndroidSync.syncNow(); status = JellyAndroidSync.status }.start()
            }) { Text("Save and sync") }
            OutlinedButton(onClick = { token = JellyAndroidSync.newToken() }) { Text("New token") }
        }
        Text(status, style = MaterialTheme.typography.bodySmall)
    }
}
