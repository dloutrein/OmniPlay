package com.omniplay.app.ui.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Share
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.omniplay.app.model.MediaItem

/**
 * Pictures shown in the app, full screen: swipe (or ◀ ▶ on a remote) for the other pictures in
 * the same folder; Back closes. Share sends the picture to another app; Delete removes its file
 * (after asking).
 */
@Composable
fun ImageViewerOverlay(
    images: List<MediaItem>,
    start: Int,
    model: (MediaItem) -> Any?,
    onClose: () -> Unit,
    onShare: (MediaItem) -> Unit = {},
    onDelete: (MediaItem) -> Unit = {}
) {
    var index by remember(images) { mutableIntStateOf(start.coerceIn(0, (images.size - 1).coerceAtLeast(0))) }
    var confirmDelete by remember { mutableStateOf<MediaItem?>(null) }
    val item = images.getOrNull(index) ?: return
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    BackHandler(onBack = onClose)
    fun go(delta: Int) { index = (index + delta).coerceIn(0, images.size - 1) }
    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .focusRequester(focus)
            .focusable()
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (e.key) {
                    Key.DirectionLeft -> { go(-1); true }
                    Key.DirectionRight -> { go(1); true }
                    else -> false
                }
            }
            .pointerInput(images.size) {
                var drag = 0f
                detectHorizontalDragGestures(
                    onDragStart = { drag = 0f },
                    onDragEnd = { if (drag > 120f) go(-1) else if (drag < -120f) go(1) },
                    onHorizontalDrag = { _, dx -> drag += dx }
                )
            }
    ) {
        AsyncImage(model = model(item), contentDescription = item.name, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        Text(
            if (images.size > 1) "${item.name}  ·  ${index + 1}/${images.size}" else item.name,
            color = Color.White,
            modifier = Modifier.align(Alignment.BottomCenter).padding(16.dp)
                .clip(RoundedCornerShape(50)).background(Color(0x99000000)).padding(horizontal = 12.dp, vertical = 6.dp)
        )
        Row(Modifier.align(Alignment.TopEnd).padding(8.dp)) {
            IconButton(onClick = { onShare(item) }) {
                Icon(Icons.Rounded.Share, contentDescription = "Share", tint = Color.White)
            }
            IconButton(onClick = { confirmDelete = item }) {
                Icon(Icons.Rounded.Delete, contentDescription = "Delete", tint = Color.White)
            }
            IconButton(onClick = onClose) {
                Icon(Icons.Rounded.Close, contentDescription = "Close", tint = Color.White)
            }
        }
    }
    confirmDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete this picture?") },
            text = { Text("${target.name} will be deleted from its folder. This can't be undone.") },
            confirmButton = { TextButton(onClick = { confirmDelete = null; onDelete(target) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } }
        )
    }
}
