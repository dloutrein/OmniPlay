package com.omniplay.app.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.omniplay.app.playback.AudioSync

/** The player menu's audio delay: − / value / + (changes apply right away), and Reset. */
@Composable
fun AudioDelayControl() {
    val context = LocalContext.current
    val delay by AudioSync.delayMs.collectAsState()
    Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
        Text("Audio delay", style = MaterialTheme.typography.labelLarge)
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { AudioSync.adjust(context, -AudioSync.STEP_MS) }) {
                Text("−", style = MaterialTheme.typography.titleLarge)
            }
            Text(AudioSync.label(delay), textAlign = TextAlign.Center, modifier = Modifier.widthIn(min = 72.dp))
            IconButton(onClick = { AudioSync.adjust(context, AudioSync.STEP_MS) }) {
                Text("+", style = MaterialTheme.typography.titleLarge)
            }
            TextButton(onClick = { AudioSync.set(context, 0) }, enabled = delay != 0L) { Text("Reset") }
        }
        Text(
            "Sound before the picture: press +. Sound late: press −.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
