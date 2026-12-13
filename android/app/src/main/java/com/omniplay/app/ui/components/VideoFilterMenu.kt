package com.omniplay.app.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.omniplay.app.playback.VideoFilters

/** The player menu's picture filters (old TV looks): one picked at a time, applied right away. */
@Composable
fun VideoFilterMenu(onPick: (VideoFilters.Filter) -> Unit) {
    val current by VideoFilters.current.collectAsState()
    Text("Picture filter", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 12.dp, top = 6.dp))
    VideoFilters.Filter.entries.forEach { filter ->
        DropdownMenuItem(
            text = {
                Column {
                    Text(filter.label)
                    Text(filter.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            leadingIcon = { RadioButton(selected = filter == current, onClick = null) },
            onClick = { onPick(filter) }
        )
    }
}
