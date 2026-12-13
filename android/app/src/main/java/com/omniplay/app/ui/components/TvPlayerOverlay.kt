package com.omniplay.app.ui.components

import android.view.View
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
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
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.compose.material.icons.filled.Settings
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.omniplay.app.tv.ProviderWidevineCallback
import com.omniplay.app.tv.TvStream
import androidx.media3.common.MediaItem as ExoMediaItem

/**
 * Full-screen live-TV playback for a TV provider channel: a DASH (or HLS) stream, decrypted on the device
 * by Widevine when the channel is protected — the same way the provider's app plays it. Back closes it.
 * A channel that the device can't decrypt (or that this TV doesn't support) shows the error.
 */
@OptIn(UnstableApi::class)
@Composable
fun TvPlayerOverlay(stream: TvStream, channelName: String, onClose: () -> Unit) {
    val context = LocalContext.current
    var error by remember { mutableStateOf<String?>(null) }
    var buffering by remember { mutableStateOf(true) }

    val player = remember {
        val httpFactory = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
        val source: MediaSource = buildSource(stream, httpFactory)
        ExoPlayer.Builder(context, com.omniplay.app.playback.AudioSync.renderersFactory(context).setEnableDecoderFallback(true))
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                true
            )
            .build()
            .apply {
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        buffering = state == Player.STATE_BUFFERING
                    }
                    override fun onPlayerError(e: PlaybackException) {
                        error = friendly(e)
                    }
                })
                setMediaSource(source)
                prepare()
                playWhenReady = true
            }
    }
    DisposableEffect(Unit) { onDispose { player.release() } }
    var playerView by remember { mutableStateOf<PlayerView?>(null) }
    var controlsVisible by remember { mutableStateOf(false) }
    var settingsOpen by remember { mutableStateOf(false) }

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
    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        FullScreenTvWindow()
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                .onPreviewKeyEvent { event ->
                    // A key reaching Compose while the controls are hidden means the player lost
                    // focus (it was on a control that just disappeared): hand it back and show the
                    // controls instead of swallowing the key.
                    val view = playerView
                    if (view != null && !controlsVisible && !view.hasFocus()) {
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
                        // When the controls hide, focus goes back to the player itself: otherwise it
                        // stays on the hidden Pause button and the remote can't bring them back.
                        setControllerVisibilityListener(
                            PlayerView.ControllerVisibilityListener { visibility ->
                                controlsVisible = visibility == View.VISIBLE
                                if (visibility != View.VISIBLE) post { requestFocus() }
                            }
                        )
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        setShutterBackgroundColor(android.graphics.Color.BLACK)
                        setBackgroundColor(android.graphics.Color.BLACK)
                        keepScreenOn = true
                        isFocusable = true
                        isFocusableInTouchMode = true
                        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        post { requestFocus() }
                    }
                }
            )
            if (error != null) {
                Text(
                    "Can't play $channelName.\n$error",
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.align(Alignment.Center).padding(32.dp)
                )
            } else if (buffering) {
                CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
            }
            // Player settings (audio delay), with the controls.
            if (controlsVisible || settingsOpen) {
                Box(Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                    androidx.compose.material3.IconButton(onClick = { settingsOpen = true }) {
                        androidx.compose.material3.Icon(
                            androidx.compose.material.icons.Icons.Filled.Settings,
                            contentDescription = "Player settings",
                            tint = Color.White
                        )
                    }
                    androidx.compose.material3.DropdownMenu(expanded = settingsOpen, onDismissRequest = { settingsOpen = false }) {
                        AudioDelayControl()
                    }
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
private fun buildSource(stream: TvStream, httpFactory: DefaultHttpDataSource.Factory): MediaSource {
    val item = ExoMediaItem.fromUri(stream.url)
    if (!stream.isDash) {
        // HLS or a plain URL; HLS is the only other format the provider returns.
        return if (stream.url.contains(".m3u8")) HlsMediaSource.Factory(httpFactory).createMediaSource(item)
        else ProgressiveMediaSource.Factory(httpFactory).createMediaSource(item)
    }
    val factory = DashMediaSource.Factory(httpFactory)
    if (stream.drmToken != null) {
        val drmManager = DefaultDrmSessionManager.Builder()
            .setUuidAndExoMediaDrmProvider(ProviderWidevineCallback.WIDEVINE_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
            .setMultiSession(false)
            .build(ProviderWidevineCallback(stream.licenseUrl, stream.drmToken, stream.url))
        factory.setDrmSessionManagerProvider { drmManager }
    }
    return factory.createMediaSource(item)
}

private fun friendly(e: PlaybackException): String = when (e.errorCode) {
    PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED,
    PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR,
    PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED,
    PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED ->
        "This device couldn't get a licence for the channel."
    PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR,
    PlaybackException.ERROR_CODE_DRM_DISALLOWED_OPERATION ->
        "This device isn't allowed to play this protected channel."
    else -> e.localizedMessage ?: "Playback failed."
}

/** Full-screen, system bars hidden, screen kept on. */
@Composable
private fun FullScreenTvWindow() {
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
