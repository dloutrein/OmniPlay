package com.omniplay.app.ui.components

import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.focus.focusRequester
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.omniplay.app.model.MediaItem
import com.omniplay.app.network.SmbStreamStats
import com.omniplay.app.playback.SubtitleFinder
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import androidx.media3.common.MediaItem as ExoMediaItem

/**
 * Full-screen in-app playback, for network items (streamed live from the share via
 * SmbDataSource) and local video/audio alike: black background, the video letterboxed to fit,
 * system bars hidden, screen kept on, no title. Back closes it.
 *
 * Playback info (top left: buffer level, real network speed, codecs and the decoders the device
 * picked, dropped frames) is off by default; the ⚙ button shown with the controls turns it on, and
 * the choice is remembered. A playback error is always shown, so a file that won't play says why.
 */
@OptIn(UnstableApi::class)
@Composable
fun PlayerOverlay(
    item: MediaItem,
    streamUrl: String,
    dataSourceFactory: DataSource.Factory,
    isNetwork: Boolean,
    onClose: () -> Unit,
    /** Subtitle files found next to the video, added as tracks (the player waits a few seconds at most). */
    findSubtitles: suspend () -> List<ExoMediaItem.SubtitleConfiguration> = { emptyList() },
    /** The next episode, offered (and started after a countdown) when this one ends. */
    nextItem: MediaItem? = null,
    onPlayNext: (MediaItem) -> Unit = {}
) {
    val context = LocalContext.current
    val diagnostics = remember { PlaybackDiagnostics() }
    val player = remember {
        // Decoder fallback: if the preferred (usually hardware) decoder fails to start for a
        // file, try the device's other decoders before giving up.
        // Extension renderers on: the device's own decoders first, and ffmpeg for audio none of
        // them (or the TV/soundbar) can take, e.g. Dolby Digital Plus, DTS or TrueHD.
        // (With the audio delay set in the player's menu applied to the audio output.)
        val renderers = com.omniplay.app.playback.AudioSync.renderersFactory(context).setEnableDecoderFallback(true)
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        ExoPlayer.Builder(context, renderers)
            // Wrapped so side-loaded subtitles (file:// copies in the cache) open too, whatever
            // reads the video itself (SMB for shares).
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(context, dataSourceFactory)))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                /* handleAudioFocus= */ true
            )
            .build()
            .apply {
                addAnalyticsListener(diagnostics)
                playWhenReady = true
            }
    }
    // Picture filter (old TV looks) picked in the player's menu; on from the start if one was picked before.
    var filtersInstalled by remember {
        com.omniplay.app.playback.VideoFilters.load(context)
        mutableStateOf(com.omniplay.app.playback.VideoFilters.ensureInstalled(player, installed = false, playing = false))
    }
    // Resume where you left off: the position is saved every few seconds and when closing.
    val resume = remember { com.omniplay.app.playback.ResumeStore(context) }
    var resumedAt by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(player) {
        val savedPosition = async { resume.load(item) }
        // Subtitle files are looked for first (they're part of what gets prepared); the subtitle
        // language picked last time is shown again when there is one.
        val subtitles = withTimeoutOrNull(SUBTITLE_WAIT_MS) { findSubtitles() }.orEmpty()
        val preferred = SubtitleFinder.preferredLanguage(context)
        if (preferred != null && preferred != "off") {
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setPreferredTextLanguage(preferred).build()
        }
        player.setMediaItem(ExoMediaItem.Builder().setUri(streamUrl).setSubtitleConfigurations(subtitles).build())
        player.prepare()
        savedPosition.await()?.let { at ->
            player.seekTo(at)
            resumedAt = at
        }
        var ticks = 0
        while (true) {
            delay(5_000)
            ticks++
            if (player.isPlaying) resume.save(item, player.currentPosition, player.duration, share = ticks % 3 == 0)
        }
    }
    LaunchedEffect(resumedAt) {
        if (resumedAt != null) {
            delay(8_000)
            resumedAt = null
        }
    }
    // Watched to the end: remembered for Home's "Next up", and the next episode is offered.
    var ended by remember { mutableStateOf(false) }
    DisposableEffect(player) {
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == androidx.media3.common.Player.STATE_ENDED) {
                    ended = true
                    resume.markFinished(item)
                }
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    // Subtitles picked (or turned off) in the player's menu: remembered for the next video.
    DisposableEffect(player) {
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) {
                val chosen = parameters.overrides.values.firstOrNull { it.type == C.TRACK_TYPE_TEXT && it.trackIndices.isNotEmpty() }
                when {
                    chosen != null -> chosen.mediaTrackGroup.getFormat(chosen.trackIndices[0]).language
                        ?.takeIf { it.isNotBlank() && it != C.LANGUAGE_UNDETERMINED }
                        ?.let { SubtitleFinder.savePreferredLanguage(context, it) }
                    C.TRACK_TYPE_TEXT in parameters.disabledTrackTypes || parameters.ignoredTextSelectionFlags != 0 ->
                        SubtitleFinder.savePreferredLanguage(context, null)
                }
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    // The remembered language picks the file's "default" track in it, often a "Forced" one (signs
    // and foreign lines only: blank nearly all the time). Full subtitles in that language win, as
    // on the PC, unless a track was picked in the menu.
    DisposableEffect(player) {
        var checked = false
        val listener = object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                if (checked) return
                val text = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
                if (text.isEmpty()) return
                checked = true
                val preferred = SubtitleFinder.preferredLanguage(context)?.takeIf { it != "off" } ?: return
                if (player.trackSelectionParameters.overrides.values.any { it.type == C.TRACK_TYPE_TEXT }) return
                val shown = text.firstNotNullOfOrNull { g -> (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it) } }
                    ?: return
                if (!isForcedSubtitle(shown)) return
                val language = shown.language ?: preferred
                for (g in text) for (i in 0 until g.length) {
                    val f = g.getTrackFormat(i)
                    if (g.isTrackSupported(i) && !isForcedSubtitle(f) && sameLanguage(f.language, language)) {
                        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
                            .build()
                        return
                    }
                }
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    // A subtitle track inside the video turned on mid-playback gets nothing until the player has
    // played through what it had already read ahead (a minute or so of missing lines): the file is
    // opened again at the same moment instead, so the new track is read from there.
    DisposableEffect(player) {
        var shownTrack: String? = null
        var seenText = false
        val listener = object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                val text = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
                if (text.isEmpty()) return // also while it's opened again
                val now = text.firstNotNullOfOrNull { g ->
                    (0 until g.length).firstOrNull { g.isTrackSelected(it) }?.let { g.getTrackFormat(it).let { f -> "${f.id}|${f.language}|${f.label}" } }
                }
                val before = shownTrack
                shownTrack = now
                if (!seenText) {
                    seenText = true
                    return
                }
                if (now == null || now == before) return
                val current = player.currentMediaItem ?: return
                player.setMediaItem(current, player.currentPosition)
                player.prepare()
            }
        }
        player.addListener(listener)
        onDispose { player.removeListener(listener) }
    }
    DisposableEffect(Unit) {
        onDispose {
            // Closed in the last few percent (the credits): counts as watched too.
            if (!ended && player.duration > 0 && player.currentPosition >= player.duration * 0.95) resume.markFinished(item)
            // Closed while still looking for subtitles: nothing played, keep the saved position.
            if (player.mediaItemCount > 0) resume.save(
                item, player.currentPosition, player.duration,
                ended = player.playbackState == androidx.media3.common.Player.STATE_ENDED, share = true
            )
            player.release()
        }
    }

    var controlsVisible by remember { mutableStateOf(false) }
    val prefs = remember { context.getSharedPreferences("player", android.content.Context.MODE_PRIVATE) }
    var showInfo by remember { mutableStateOf(prefs.getBoolean(SHOW_INFO_KEY, false)) }
    var settingsOpen by remember { mutableStateOf(false) }
    var playerView by remember { mutableStateOf<PlayerView?>(null) }
    // Whenever the controls hide (or the settings menu closes), give the remote's focus back to the
    // player: if it was on the ⚙ button when that disappeared, nothing had focus anymore and the
    // remote could no longer bring the controls back (only Back worked).
    LaunchedEffect(controlsVisible, settingsOpen) {
        if (!controlsVisible && !settingsOpen && !(ended && nextItem != null)) playerView?.requestFocus()
    }
    var snapshot by remember { mutableStateOf<DiagnosticsSnapshot?>(null) }
    LaunchedEffect(player) {
        var previous = SmbStreamStats.snapshot()
        while (true) {
            delay(1000)
            val now = SmbStreamStats.snapshot()
            snapshot = diagnostics.snapshot(player, item.extension, if (isNetwork) previous to now else null)
            previous = now
        }
    }

    // The settings button follows the player's controls. Their show/hide callback can be missed
    // (e.g. when playback starts without them), so their actual state is checked too.
    LaunchedEffect(playerView) {
        while (true) {
            kotlinx.coroutines.delay(500)
            val view = playerView ?: continue
            val visible = view.isControllerFullyVisible
            if (controlsVisible != visible) controlsVisible = visible
        }
    }
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        FullScreenDialogWindow()
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .onPreviewKeyEvent { event ->
                    // A key reaching Compose while the controls are hidden means the player lost
                    // focus: hand it back and show the controls instead of swallowing the key.
                    val view = playerView
                    if (view != null && !controlsVisible && !settingsOpen && !view.hasFocus() && !(ended && nextItem != null)) {
                        if (event.type == KeyEventType.KeyDown) {
                            view.requestFocus()
                            view.showController()
                        }
                        true
                    } else {
                        false
                    }
                }
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        playerView = this
                        this.player = player
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        setShutterBackgroundColor(android.graphics.Color.BLACK)
                        setBackgroundColor(android.graphics.Color.BLACK)
                        setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
                        // The CC button: external subtitle files and the ones inside the video.
                        setShowSubtitleButton(true)
                        keepScreenOn = true
                        setControllerVisibilityListener(
                            PlayerView.ControllerVisibilityListener { visibility ->
                                // Fully visible, not just VISIBLE: when the controls auto-hide, the
                                // buttons fade out first while the controller view stays VISIBLE (only
                                // its thin progress bar left) for a while, and the ⚙ button must go
                                // away together with the other buttons.
                                val shown = visibility == View.VISIBLE && isControllerFullyVisible
                                controlsVisible = shown
                                // Straight away too (not only on the next recomposition): focus must not
                                // stay on a control that just disappeared.
                                if (!shown && !settingsOpen && !(ended && nextItem != null)) post { requestFocus() }
                            }
                        )
                        // A TV remote's D-pad only reaches the player's own key handling (play/
                        // pause, seek, show controls) if the view can actually take focus.
                        isFocusable = true
                        isFocusableInTouchMode = true
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        post { requestFocus() }
                    }
                }
            )
            val current = snapshot
            if (current != null && (current.error != null || (showInfo && (controlsVisible || current.buffering)))) {
                DiagnosticsPanel(current, showInfo, Modifier.align(Alignment.TopStart).padding(16.dp))
            }
            if (ended && nextItem != null) {
                UpNextCard(nextItem, Modifier.align(Alignment.BottomEnd).padding(32.dp), onPlay = { onPlayNext(nextItem) })
            }
            resumedAt?.let { at ->
                Row(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp)
                        .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Resumed at ${formatPosition(at)}", color = Color.White, style = MaterialTheme.typography.bodySmall)
                    androidx.compose.material3.TextButton(onClick = {
                        player.seekTo(0)
                        resume.clear(item)
                        resumedAt = null
                        playerView?.requestFocus()
                    }) { Text("Start over") }
                }
            }
            if (controlsVisible || settingsOpen) {
                Box(Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                    androidx.compose.material3.IconButton(onClick = { settingsOpen = true }) {
                        androidx.compose.material3.Icon(
                            Icons.Filled.Settings,
                            contentDescription = "Player settings",
                            tint = Color.White
                        )
                    }
                    androidx.compose.material3.DropdownMenu(expanded = settingsOpen, onDismissRequest = { settingsOpen = false }) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text("Show playback info") },
                            leadingIcon = {
                                androidx.compose.material3.Checkbox(checked = showInfo, onCheckedChange = null)
                            },
                            onClick = {
                                showInfo = !showInfo
                                prefs.edit().putBoolean(SHOW_INFO_KEY, showInfo).apply()
                                settingsOpen = false
                            }
                        )
                        androidx.compose.material3.HorizontalDivider()
                        AudioDelayControl()
                        androidx.compose.material3.HorizontalDivider()
                        VideoFilterMenu { filter ->
                            com.omniplay.app.playback.VideoFilters.select(context, filter)
                            filtersInstalled = com.omniplay.app.playback.VideoFilters.ensureInstalled(player, filtersInstalled, playing = true)
                        }
                    }
                }
            }
        }
    }
}

/** Makes the dialog's own window cover the whole screen, with the status/navigation bars hidden. */
@Composable
private fun FullScreenDialogWindow() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.parent as? DialogWindowProvider)?.window
        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.BLACK))
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            WindowCompat.setDecorFitsSystemWindows(window, false)
            WindowCompat.getInsetsController(window, window.decorView).apply {
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                hide(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose { }
    }
}

private const val SHOW_INFO_KEY = "showPlaybackInfo"
/** Longest the player waits for the subtitle search before starting without subtitles. */
private const val SUBTITLE_WAIT_MS = 8_000L

private fun formatPosition(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** The error (always), plus the playback info lines when [showInfo] is on. */
@Composable
private fun DiagnosticsPanel(snapshot: DiagnosticsSnapshot, showInfo: Boolean, modifier: Modifier) {
    Column(
        modifier
            .widthIn(max = 720.dp)
            .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(8.dp))
            .padding(12.dp)
    ) {
        snapshot.error?.let {
            Text("Playback error", color = Color(0xFFFF8A80), style = MaterialTheme.typography.titleSmall)
            Text(it, color = Color.White, style = MaterialTheme.typography.bodySmall)
        }
        if (showInfo) snapshot.lines.forEach { line ->
            Text(line, color = Color.White, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * "Up next" when an episode ends: the next one starts after a 10 s countdown, or right away with
 * Play now; Cancel stays on this one (Back then closes the player as usual).
 */
@Composable
private fun UpNextCard(next: MediaItem, modifier: Modifier, onPlay: () -> Unit) {
    var cancelled by remember { mutableStateOf(false) }
    var seconds by remember { mutableStateOf(10) }
    val playFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { playFocus.requestFocus() }
        while (seconds > 0) {
            delay(1_000)
            if (cancelled) return@LaunchedEffect
            seconds--
        }
        onPlay()
    }
    if (cancelled) return
    Column(
        modifier
            .widthIn(max = 360.dp)
            .background(Color(0xF0141821), RoundedCornerShape(16.dp))
            .padding(20.dp)
    ) {
        Text("UP NEXT · ${seconds}s", color = com.omniplay.app.ui.theme.Coral, style = MaterialTheme.typography.labelMedium)
        Text(displayTitle(next), color = Color.White, style = MaterialTheme.typography.titleMedium, maxLines = 2)
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
            androidx.compose.material3.Button(onClick = onPlay, modifier = Modifier.focusRequester(playFocus)) { Text("Play now") }
            androidx.compose.material3.OutlinedButton(onClick = { cancelled = true }) { Text("Cancel", color = Color.White) }
        }
    }
}

/** Signs and foreign lines only ("English [Forced]"): flagged so, or named so. */
private fun isForcedSubtitle(format: Format): Boolean =
    format.selectionFlags and C.SELECTION_FLAG_FORCED != 0 || format.label?.contains("forced", ignoreCase = true) == true

/** "en", "eng", "en-US"… as one language. */
private fun sameLanguage(a: String?, b: String?): Boolean {
    fun base(code: String?) = code?.substringBefore('-')?.lowercase()?.let { java.util.Locale(it).language }
    return a != null && b != null && base(a) == base(b)
}
