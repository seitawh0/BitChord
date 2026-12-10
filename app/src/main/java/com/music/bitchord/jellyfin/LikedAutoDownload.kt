package com.music.bitchord.jellyfin

import android.content.Context
import com.music.bitchord.data.jellyfin.JellyfinBackend
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.download.Downloads
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * JellyChord: keeps every liked Jellyfin song on the device, so the Liked playlist plays offline.
 *
 * It only queues what is not saved yet ([Downloads.enqueue] skips tracks already on disk or in
 * the queue), and it stays quiet on a connection the download settings do not allow, so a
 * long Liked list never turns into a column of refused rows.
 */
object LikedAutoDownload {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Queues every liked song that is not on the device yet. Returns how many were handed to the queue. */
    suspend fun syncAll(context: Context): Int {
        if (!JellyfinBackend.isSignedIn || !JellyfinBackend.autoDownloadLiked.value) return 0
        if (!AppSettings.downloadsAllowedNow) return 0
        val liked = runCatching { JellyfinBackend.likedSongs() }.getOrNull() ?: return 0
        liked.forEach { Downloads.enqueue(context, it, from = "Liked songs") }
        return liked.size
    }

    /** A song was just liked: save that one. */
    fun onLiked(context: Context, itemId: String) {
        if (!JellyfinBackend.autoDownloadLiked.value || !AppSettings.downloadsAllowedNow) return
        val app = context.applicationContext
        scope.launch {
            val song = runCatching { JellyfinBackend.songById(itemId) }.getOrNull() ?: return@launch
            Downloads.enqueue(app, song, from = "Liked songs")
        }
    }
}
