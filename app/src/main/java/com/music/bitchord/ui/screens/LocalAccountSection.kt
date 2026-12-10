package com.music.bitchord.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.music.bitchord.sync.JellyAndroidSync
import com.music.bitchord.ui.icons.SfIcons

/**
 * First card of Accounts & Integrations: the local account that keeps plays, likes and the
 * profile in step across devices. A token comes first (create one or paste the other device's);
 * name and photo follow the token, so a second device gets both after its first sync.
 */
@Composable
internal fun LocalAccountGroup() {
    val context = LocalContext.current
    val rev = JellyAndroidSync.rev.intValue
    val photoRev = JellyAndroidSync.photoVersion.intValue
    val token = remember(rev) { JellyAndroidSync.token }
    val name = remember(rev) { JellyAndroidSync.name }
    val status = remember(rev) { JellyAndroidSync.status }
    val photo = remember(photoRev) { JellyAndroidSync.photo() }
    var showToken by remember { mutableStateOf(false) }
    var showName by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { JellyAndroidSync.setPhoto(it) }
    }

    if (token.isNullOrBlank()) {
        SettingsGroup(
            footer = "One token on every device is one account: name, photo, listening time and favourites follow it.",
            topSpacing = 0.dp,
        ) {
            SettingsRow(
                icon = SfIcons.Add,
                title = "Create token",
                subtitle = "Start a local account on this device",
                onClick = {
                    JellyAndroidSync.token = JellyAndroidSync.newToken()
                    Thread { JellyAndroidSync.syncNow() }.start()
                },
            )
            RowDivider()
            SettingsRow(
                icon = SfIcons.Key,
                title = "Enter token",
                subtitle = "Use the token from your other device",
                onClick = { showToken = true },
            )
        }
    } else {
        SettingsGroup(
            footer = "The token carries your name and photo to every device that uses it.",
            topSpacing = 0.dp,
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (photo != null) {
                    Image(
                        photo.asImageBitmap(), null,
                        Modifier.size(52.dp).clip(CircleShape), contentScale = ContentScale.Crop,
                    )
                } else {
                    Box(
                        Modifier.size(52.dp).clip(CircleShape).background(MaterialTheme.colorScheme.outline),
                        contentAlignment = Alignment.Center,
                    ) { Icon(SfIcons.Person, null, tint = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        name.ifBlank { "Local account" },
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "Local account · $status",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            RowDivider()
            SettingsRow(
                icon = SfIcons.Person,
                title = "Name",
                value = name.ifBlank { "Not set" },
                onClick = { showName = true },
            )
            RowDivider()
            SettingsRow(
                icon = SfIcons.Add,
                title = "Profile photo",
                value = if (photo == null) "Add" else "Change",
                onClick = { pick.launch("image/*") },
            )
            RowDivider()
            SettingsRow(
                icon = SfIcons.Key,
                title = "Token",
                subtitle = "Tap to copy · " + token.take(5) + "…" + token.takeLast(4),
                onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("JellyChord token", token))
                },
            )
            RowDivider()
            SettingsRow(
                icon = SfIcons.CloudDone,
                title = "Sync now",
                subtitle = status,
                onClick = { Thread { JellyAndroidSync.syncNow() }.start() },
            )
            HorizontalDivider(thickness = 0.5.dp, color = MaterialTheme.colorScheme.outline)
            DestructiveRow(label = "Remove local account", onClick = { JellyAndroidSync.clear() })
        }
    }

    if (showToken) {
        var input by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showToken = false },
            title = { Text("Enter token") },
            text = {
                OutlinedTextField(
                    value = input, onValueChange = { input = it },
                    label = { Text("Token") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (input.isNotBlank()) {
                        JellyAndroidSync.token = input
                        Thread { JellyAndroidSync.syncNow() }.start()
                    }
                    showToken = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showToken = false }) { Text("Cancel") } },
        )
    }
    if (showName) {
        var input by remember { mutableStateOf(name) }
        AlertDialog(
            onDismissRequest = { showName = false },
            title = { Text("Name") },
            text = {
                OutlinedTextField(
                    value = input, onValueChange = { input = it },
                    label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    JellyAndroidSync.name = input
                    Thread { JellyAndroidSync.syncNow() }.start()
                    showName = false
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { showName = false }) { Text("Cancel") } },
        )
    }
}
