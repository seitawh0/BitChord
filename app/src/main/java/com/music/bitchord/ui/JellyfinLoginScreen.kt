package com.music.bitchord.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.Icon
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.music.bitchord.data.jellyfin.JellyfinBackend
import kotlinx.coroutines.launch

/** Shown until a Jellyfin session exists. The password is sent once; only the token is kept. */
@Composable
fun JellyfinLoginScreen() {
    var server by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun submit() {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            JellyfinBackend.login(server, user, password)
                .onFailure { error = it.message ?: "Could not sign in" }
            busy = false
        }
    }

    val scheme = MaterialTheme.colorScheme
    val accent = Brush.linearGradient(listOf(scheme.primary, scheme.tertiary))
    val fieldShape = RoundedCornerShape(16.dp)
    val fieldColors = TextFieldDefaults.colors(
        focusedContainerColor = scheme.surfaceVariant.copy(alpha = 0.55f),
        unfocusedContainerColor = scheme.surfaceVariant.copy(alpha = 0.40f),
        focusedIndicatorColor = Color.Transparent,
        unfocusedIndicatorColor = Color.Transparent,
        errorIndicatorColor = Color.Transparent,
        disabledIndicatorColor = Color.Transparent,
    )

    Box(
        Modifier.fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(lerp(scheme.background, scheme.primary, 0.28f), scheme.background, scheme.background),
                ),
            )
            .statusBarsPadding().navigationBarsPadding().imePadding(),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 28.dp)
                .align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(84.dp).clip(RoundedCornerShape(24.dp)).background(accent),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.MusicNote, contentDescription = null, tint = Color.White, modifier = Modifier.size(44.dp))
            }
            Spacer(Modifier.height(4.dp))
            Text("JellyChord Connect", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = scheme.onBackground)
            Text(
                "Sign in to your Jellyfin server",
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(14.dp))
            TextField(
                value = server, onValueChange = { server = it }, singleLine = true, shape = fieldShape, colors = fieldColors,
                label = { Text("Server address") }, placeholder = { Text("192.168.1.5:8096") },
                leadingIcon = { Icon(Icons.Rounded.Dns, contentDescription = null) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            TextField(
                value = user, onValueChange = { user = it }, singleLine = true, shape = fieldShape, colors = fieldColors,
                label = { Text("Username") },
                leadingIcon = { Icon(Icons.Rounded.Person, contentDescription = null) },
                modifier = Modifier.fillMaxWidth(),
            )
            TextField(
                value = password, onValueChange = { password = it }, singleLine = true, shape = fieldShape, colors = fieldColors,
                label = { Text("Password") },
                leadingIcon = { Icon(Icons.Rounded.Lock, contentDescription = null) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            error?.let {
                Text(it, color = scheme.error, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(6.dp))
            val canSubmit = !busy && server.isNotBlank() && user.isNotBlank()
            Box(
                Modifier.fillMaxWidth().height(54.dp).clip(RoundedCornerShape(27.dp))
                    .background(if (canSubmit) accent else Brush.linearGradient(listOf(scheme.surfaceVariant, scheme.surfaceVariant)))
                    .clickable(enabled = canSubmit, onClick = ::submit),
                contentAlignment = Alignment.Center,
            ) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = Color.White)
                } else {
                    Text(
                        "Sign in", fontWeight = FontWeight.SemiBold,
                        color = if (canSubmit) Color.White else scheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
