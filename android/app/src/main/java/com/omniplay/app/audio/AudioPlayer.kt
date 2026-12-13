package com.omniplay.app.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the audio bar shows. */
data class NowPlaying(
    val title: String,
    val subtitle: String,
    val artwork: String?,
    /** A radio station (no seeking, no saved position). */
    val live: Boolean,
    val playing: Boolean = false,
    val buffering: Boolean = true,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val error: String? = null,
    val episode: Episode? = null,
    val station: RadioStation? = null
)

/**
 * Plays radio and podcast episodes in the app (one at a time), keeps going on other screens,
 * and saves an episode's position every few seconds so it can be continued (Home).
 */
@OptIn(UnstableApi::class)
class AudioPlayer(private val context: Context, private val library: AudioLibrary) {
    private val main = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null

    /** Reconnect attempts for the current radio stream (reset once it plays again). */
    private var retries = 0

    fun exoPlayer(): ExoPlayer? = player

    private val _now = MutableStateFlow<NowPlaying?>(null)
    val now: StateFlow<NowPlaying?> = _now.asStateFlow()

    private val ticker = object : Runnable {
        override fun run() {
            val p = player ?: return
            val cur = _now.value ?: return
            val dur = p.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: cur.durationMs
            _now.value = cur.copy(positionMs = p.currentPosition, durationMs = dur)
            cur.episode?.let { ep -> if (p.currentPosition > 0) library.saveProgress(ep, p.currentPosition, dur) }
            main.postDelayed(this, 5000)
        }
    }

    private fun ensurePlayer(): ExoPlayer = player ?: ExoPlayer.Builder(context.applicationContext)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .setHandleAudioBecomingNoisy(true)
        .build().also { p ->
            p.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    if (isPlaying) retries = 0
                    _now.value = _now.value?.copy(playing = isPlaying, error = if (isPlaying) null else _now.value?.error)
                }
                override fun onPlaybackStateChanged(state: Int) {
                    val cur = _now.value ?: return
                    _now.value = cur.copy(buffering = state == Player.STATE_BUFFERING)
                    if (state == Player.STATE_ENDED) {
                        cur.episode?.let { ep -> library.saveProgress(ep, p.duration, p.duration) }
                        // A radio stream never really ends: the connection dropped.
                        cur.station?.let { reconnect(it) }
                    }
                }
                override fun onPlayerError(error: PlaybackException) {
                    val station = _now.value?.station
                    if (station != null && reconnect(station)) return
                    _now.value = _now.value?.copy(playing = false, buffering = false, error = "Couldn't play this (${error.errorCodeName}).")
                }
            })
            player = p
        }

    /**
     * A radio stream dropped (network change, Wi-Fi to mobile, the server hiccuped): connects
     * again a few seconds later, up to 5 times in a row. False once it gives up.
     */
    private fun reconnect(station: RadioStation): Boolean {
        if (retries >= 5) return false
        retries++
        _now.value = _now.value?.copy(buffering = true, error = null)
        main.postDelayed({
            val p = player ?: return@postDelayed
            if (_now.value?.station?.id != station.id) return@postDelayed
            p.setMediaItem(radioItem(station))
            p.prepare()
            p.play()
        }, 2000L * retries)
        return true
    }

    private fun radioItem(station: RadioStation) = MediaItem.Builder().setUri(station.url)
        .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder().setTitle(station.name).setArtist(station.country)
            .setArtworkUri(station.favicon?.let(android.net.Uri::parse)).build())
        .build()

    /** The background service (media notification, lock screen controls) while something plays. */
    private fun startService() {
        runCatching {
            context.startService(android.content.Intent(context, AudioPlaybackService::class.java))
        }
    }

    /** The radio station played last (Home's Continue row). */
    fun lastStation(): RadioStation? = runCatching {
        context.getSharedPreferences("audio_recent", Context.MODE_PRIVATE).getString("station", null)
            ?.let { kotlinx.serialization.json.Json.decodeFromString(RadioStation.serializer(), it) }
    }.getOrNull()

    fun playStation(station: RadioStation) = main.post {
        runCatching {
            context.getSharedPreferences("audio_recent", Context.MODE_PRIVATE).edit()
                .putString("station", kotlinx.serialization.json.Json.encodeToString(RadioStation.serializer(), station)).apply()
        }
        retries = 0
        val p = ensurePlayer()
        startService()
        _now.value = NowPlaying(station.name, listOfNotNull(station.country, station.codec?.let { c -> if (station.bitrate > 0) "$c ${station.bitrate} kbps" else c }).joinToString(" · "), station.favicon, live = true, station = station)
        p.setMediaItem(radioItem(station))
        p.prepare()
        p.play()
        main.removeCallbacks(ticker)
        main.postDelayed(ticker, 5000)
    }

    /** Plays [episode] from where it was left (unless finished). */
    fun playEpisode(episode: Episode) = main.post {
        val p = ensurePlayer()
        startService()
        val saved = library.progressOf(episode.id)
        val start = if (saved != null && !saved.finished) saved.positionMs else 0L
        _now.value = NowPlaying(episode.title, episode.podcastTitle, episode.artwork, live = false, episode = episode, positionMs = start, durationMs = episode.durationSec * 1000)
        p.setMediaItem(
            MediaItem.Builder().setUri(episode.url)
                .setMediaMetadata(androidx.media3.common.MediaMetadata.Builder().setTitle(episode.title).setArtist(episode.podcastTitle)
                    .setArtworkUri(episode.artwork?.let(android.net.Uri::parse)).build())
                .build(),
            start
        )
        p.prepare()
        p.play()
        main.removeCallbacks(ticker)
        main.postDelayed(ticker, 5000)
    }

    fun toggle() = main.post { player?.let { if (it.isPlaying) it.pause() else it.play() } }

    fun seekBy(ms: Long) = main.post {
        val p = player ?: return@post
        if (_now.value?.live == true) return@post
        p.seekTo((p.currentPosition + ms).coerceAtLeast(0))
        _now.value = _now.value?.copy(positionMs = p.currentPosition)
    }

    fun stop() = main.post {
        val p = player ?: return@post
        _now.value?.episode?.let { ep -> if (p.currentPosition > 0) library.saveProgress(ep, p.currentPosition, p.duration.coerceAtLeast(0)) }
        main.removeCallbacks(ticker)
        p.stop()
        // The background service goes with it (before the player is released under it).
        runCatching { context.stopService(android.content.Intent(context, AudioPlaybackService::class.java)) }
        p.release()
        player = null
        _now.value = null
    }
}
