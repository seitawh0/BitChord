package com.music.bitchord.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.jellyfin.JellyfinBackend
import com.music.bitchord.jellyfin.LikedAutoDownload
import com.music.bitchord.ui.components.IosSwitch
import com.music.bitchord.ui.icons.SfIcons
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * JellyChord: the Jellyfin settings page, as on the desktop app.
 * Server details, the signed-in account, library counts with Refresh / Scan, and offline Liked.
 */
@Composable
fun JellyfinSettingsScreen(
    contentPadding: PaddingValues,
    /** Reloads Home, Explore and Library from the server. */
    onRefreshLibrary: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val session by JellyfinBackend.session.collectAsStateWithLifecycle()
    val autoLiked by JellyfinBackend.autoDownloadLiked.collectAsStateWithLifecycle()

    var overview by remember { mutableStateOf<JellyfinBackend.ServerOverview?>(null) }
    var unreachable by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(true) }
    var recheck by remember { mutableStateOf(0) }
    LaunchedEffect(session, recheck) {
        checking = true
        runCatching { JellyfinBackend.serverOverview() }
            .onSuccess { overview = it; unreachable = false }
            .onFailure { unreachable = true }
        checking = false
    }

    // "Reloading from Jellyfin…" then "Done", which goes away after three seconds.
    var refreshStatus by remember { mutableStateOf<String?>(null) }
    var scanStatus by remember { mutableStateOf<String?>(null) }
    var confirmSignOut by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding),
    ) {
        SettingsPageTitle("Jellyfin")

        SettingsGroup(header = "Server") {
            SettingsRow(
                icon = SfIcons.Dns,
                title = overview?.name ?: "Server",
                subtitle = session?.server,
                value = overview?.version?.let { "v$it" },
            )
            RowDivider()
            SettingsRow(
                icon = SfIcons.Cloud,
                title = "Status",
                subtitle = "Tap to check again",
                value = when {
                    checking -> "Checking…"
                    unreachable -> "Unreachable"
                    else -> "Connected • ${overview?.pingMs ?: 0} ms"
                },
                onClick = { recheck++ },
            )
        }

        SettingsGroup(header = "Account") {
            SettingsRow(
                icon = SfIcons.Storage,
                title = session?.userName?.ifBlank { null } ?: "Signed in",
                subtitle = "Your Jellyfin account on this server",
            )
            RowDivider()
            SettingsRow(
                icon = SfIcons.CloudOff,
                title = if (confirmSignOut) "Tap again to sign out" else "Sign out",
                subtitle = "Downloaded songs stay on this device",
                onClick = {
                    if (confirmSignOut) {
                        JellyfinBackend.logout()
                    } else {
                        confirmSignOut = true
                        scope.launch { delay(4_000); confirmSignOut = false }
                    }
                },
            )
        }

        SettingsGroup(
            header = "Library",
            footer = "Scan asks Jellyfin to look for new files. Jellyfin only lets administrators do this.",
        ) {
            SettingsRow(
                icon = SfIcons.Storage,
                title = "Songs",
                value = overview?.songs?.toString() ?: "—",
            )
            RowDivider()
            SettingsRow(title = "Albums", value = overview?.albums?.toString() ?: "—")
            RowDivider()
            SettingsRow(title = "Artists", value = overview?.artists?.toString() ?: "—")
            RowDivider()
            SettingsRow(
                icon = SfIcons.Cloud,
                title = "Refresh library",
                subtitle = refreshStatus ?: "Reload Home, Explore and Library from Jellyfin",
                onClick = {
                    if (refreshStatus == null) {
                        refreshStatus = "Reloading from Jellyfin…"
                        onRefreshLibrary()
                        scope.launch {
                            delay(1_500)
                            refreshStatus = "Done"
                            delay(3_000)
                            refreshStatus = null
                        }
                    }
                },
            )
            RowDivider()
            SettingsRow(
                icon = SfIcons.Dns,
                title = "Scan server library",
                subtitle = scanStatus ?: "Find new files on the server",
                onClick = {
                    if (scanStatus == null) {
                        scanStatus = "Asking Jellyfin to scan…"
                        scope.launch {
                            scanStatus = runCatching { JellyfinBackend.scanServerLibrary() }
                                .fold({ "Scan started" }, { it.message ?: "Could not start the scan" })
                            delay(3_000)
                            scanStatus = null
                        }
                    }
                },
            )
        }

        SettingsGroup(
            header = "Offline",
            footer = "Liked songs are saved to this device, so the Liked playlist opens and plays without a connection. " +
                "Uses the Downloads quality and the Wi-Fi rule from Downloads settings.",
        ) {
            SettingsRow(
                icon = SfIcons.CloudDone,
                title = "Auto-download Liked",
                subtitle = if (autoLiked) "On: liked songs are saved automatically" else "Off",
                trailing = {
                    IosSwitch(
                        checked = autoLiked,
                        onCheckedChange = { on ->
                            JellyfinBackend.setAutoDownloadLiked(on)
                            if (on) scope.launch { LikedAutoDownload.syncAll(context) }
                        },
                    )
                },
            )
        }

        com.music.bitchord.sync.JellyLocalAccountCard()
    }
}
