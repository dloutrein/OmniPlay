package com.omniplay.app.playback

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Audio/video sync: an audio delay set while watching (the player's settings), applied live and
 * remembered for the next video. Positive = the sound comes later (for sound that runs ahead of the
 * picture), negative = earlier.
 *
 * How: the player times the picture by the audio's position, so the audio output reports its
 * position shifted by the delay and the picture follows. Lowering the delay holds the picture until
 * the sound catches up; raising it skips the picture ahead.
 */
object AudioSync {
    const val STEP_MS = 50L
    const val MAX_MS = 3000L
    private const val PREFS = "player"
    private const val KEY = "audio_delay_ms"

    private val _delayMs = MutableStateFlow(0L)
    val delayMs: StateFlow<Long> = _delayMs.asStateFlow()
    @Volatile private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        _delayMs.value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getLong(KEY, 0L)
    }

    fun set(context: Context, ms: Long) {
        val value = ms.coerceIn(-MAX_MS, MAX_MS)
        _delayMs.value = value
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putLong(KEY, value).apply()
    }

    fun adjust(context: Context, deltaMs: Long) = set(context, _delayMs.value + deltaMs)

    /** "+150 ms", "−200 ms", "0 ms". */
    fun label(ms: Long) = when {
        ms > 0 -> "+$ms ms"
        ms < 0 -> "−${-ms} ms"
        else -> "0 ms"
    }

    /** The player's renderers, with the audio output shifted by the current delay. */
    @OptIn(UnstableApi::class)
    fun renderersFactory(context: Context): DefaultRenderersFactory {
        load(context)
        return object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink? =
                super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)?.let { DelayedAudioSink(it) }
        }
    }

    @OptIn(UnstableApi::class)
    private class DelayedAudioSink(sink: AudioSink) : ForwardingAudioSink(sink) {
        override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
            val position = super.getCurrentPositionUs(sourceEnded)
            if (position == AudioSink.CURRENT_POSITION_NOT_SET) return position
            // Reporting the audio as further along makes the picture run ahead of it, i.e. the sound later.
            return (position + _delayMs.value * 1000).coerceAtLeast(0)
        }
    }
}
