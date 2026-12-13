package com.omniplay.app.playback

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Picture filters picked in the player's settings while watching (old TV looks and the like), drawn
 * on the GPU by one shader. Once a filter is on, switching to another applies on the next frame; the
 * first one needs the picture pipeline restarted (a short reload). Remembered for the next video.
 */
object VideoFilters {
    enum class Filter(val label: String, val description: String) {
        NONE("None", "The original picture"),
        CRT("Old CRT TV", "Curved glass, scanlines, colour fringes"),
        BW_50S("1950s black & white", "Soft grey picture, grain, a rolling band"),
        VHS("VHS tape", "Wobbly lines, colour bleed, tracking noise"),
        FILM("Old film", "Sepia, flicker, scratches and dust"),
        SEVENTIES("70s colour", "Warm, very saturated, faded blacks"),
        CONSOLE("Retro console", "Big pixels in four shades of green")
    }

    private const val PREFS = "player"
    private const val KEY = "video_filter"
    private val _current = MutableStateFlow(Filter.NONE)
    val current: StateFlow<Filter> = _current.asStateFlow()
    @Volatile private var mode = 0
    @Volatile private var loaded = false

    fun load(context: Context) {
        if (loaded) return
        loaded = true
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        _current.value = Filter.entries.firstOrNull { it.name == saved } ?: Filter.NONE
        mode = _current.value.ordinal
    }

    fun select(context: Context, filter: Filter) {
        _current.value = filter
        mode = filter.ordinal
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, filter.name).apply()
    }

    /** The effect (one shader for all filters; it reads the picked filter on every frame). */
    @OptIn(UnstableApi::class)
    val effect: GlEffect = GlEffect { _, useHdr -> FilterProgram(useHdr) }

    /**
     * Puts the filter pipeline on [player] if it isn't yet ([installed] = whether it is). Before
     * playback: just set. During playback: the video output only takes effects when it starts, so
     * the player is stopped and prepared again at the same position.
     */
    @OptIn(UnstableApi::class)
    fun ensureInstalled(player: ExoPlayer, installed: Boolean, playing: Boolean): Boolean {
        if (installed || _current.value == Filter.NONE) return installed
        player.setVideoEffects(listOf(effect))
        if (playing) {
            val wasPlaying = player.playWhenReady
            player.stop()
            player.prepare()
            player.playWhenReady = wasPlaying
        }
        return true
    }

    @OptIn(UnstableApi::class)
    private class FilterProgram(useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {
        private val program = GlProgram(VERTEX, FRAGMENT).apply {
            setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }
        private var size = floatArrayOf(1f, 1f)

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            size = floatArrayOf(inputWidth.toFloat(), inputHeight.toFloat())
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                program.use()
                program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                program.setIntUniform("uMode", mode)
                program.setFloatUniform("uTime", (presentationTimeUs % 3_600_000_000L) / 1_000_000f)
                program.setFloatsUniform("uSize", size)
                program.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            } catch (e: GlUtil.GlException) {
                throw VideoFrameProcessingException(e, presentationTimeUs)
            }
        }

        override fun release() {
            super.release()
            runCatching { program.delete() }
        }
    }

    private const val VERTEX = """
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
}
"""

    // Mode numbers = Filter ordinals (0 = none). Effects are sized for a 960x540 picture.
    private const val FRAGMENT = """
precision mediump float;
uniform sampler2D uTexSampler;
uniform int uMode;
uniform float uTime;
uniform vec2 uSize;
varying vec2 vTexSamplingCoord;

float rand(vec2 co) { return fract(sin(dot(co, vec2(12.9898, 78.233))) * 43758.5453); }
vec3 tex(vec2 uv) { return texture2D(uTexSampler, clamp(uv, 0.0, 1.0)).rgb; }
float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
float vignette(vec2 uv, float strength) { vec2 d = uv - 0.5; return clamp(1.0 - dot(d, d) * strength, 0.0, 1.0); }
vec3 saturate3(vec3 c, float s) { float l = luma(c); return mix(vec3(l), c, s); }

void main() {
  vec2 uv = vTexSamplingCoord;
  // Effects are sized for a 960x540 picture, whatever the video's real resolution.
  vec2 grid = vec2(960.0, 540.0);
  vec2 px = 1.0 / grid;
  vec3 c;
  if (uMode == 1) {
    // Old CRT TV: curved glass, scanlines, RGB phosphor mask, colour fringes, dark corners.
    vec2 d = uv - 0.5;
    vec2 cuv = 0.5 + d * (1.0 + 0.18 * dot(d, d));
    if (cuv.x < 0.0 || cuv.x > 1.0 || cuv.y < 0.0 || cuv.y > 1.0) { gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0); return; }
    c = vec3(tex(cuv + vec2(px.x * 1.5, 0.0)).r, tex(cuv).g, tex(cuv - vec2(px.x * 1.5, 0.0)).b);
    float line = 0.5 + 0.5 * cos(cuv.y * 270.0 * 6.2832);
    c *= mix(0.6, 1.0, line);
    float m = mod(floor(cuv.x * grid.x), 3.0);
    c *= m < 1.0 ? vec3(1.1, 0.85, 0.85) : (m < 2.0 ? vec3(0.85, 1.1, 0.85) : vec3(0.85, 0.85, 1.1));
    c *= 1.5 * vignette(cuv, 1.8) * (0.97 + 0.03 * sin(uTime * 50.0));
  } else if (uMode == 2) {
    // 1950s black & white TV: soft, low contrast, grainy, a slow rolling band, heavy dark corners.
    vec3 b = (tex(uv) * 2.0 + tex(uv + vec2(px.x, 0.0)) + tex(uv - vec2(px.x, 0.0)) + tex(uv + vec2(0.0, px.y)) + tex(uv - vec2(0.0, px.y))) / 6.0;
    float g = 0.12 + 0.76 * luma(b);
    g += (rand(floor(uv * grid) + uTime) - 0.5) * 0.14;
    g += 0.06 * smoothstep(0.0, 0.08, fract(uv.y + uTime * 0.07)) * (1.0 - smoothstep(0.08, 0.16, fract(uv.y + uTime * 0.07)));
    g *= vignette(uv, 2.2);
    c = vec3(g * 0.96, g, g * 1.04);
  } else if (uMode == 3) {
    // VHS tape: wobbly lines, colour bleeding to the right, noise, a tracking band at the bottom.
    float row = floor(uv.y * grid.y / 3.0);
    vec2 wuv = uv + vec2((rand(vec2(row, floor(uTime * 30.0))) - 0.5) * 0.003, 0.0);
    float band = 1.0 - smoothstep(0.0, 0.05, abs(uv.y - (0.06 + 0.02 * sin(uTime * 0.8))));
    wuv.x += band * (rand(vec2(row, uTime)) - 0.5) * 0.04;
    float y = luma(tex(wuv));
    vec3 chroma = vec3(0.0);
    for (int i = 0; i < 6; i++) chroma += tex(wuv - vec2(px.x * (2.0 + float(i) * 2.0), 0.0));
    chroma /= 6.0;
    c = saturate3(chroma + (y - luma(chroma)), 1.25);
    c = c * 0.9 + 0.06;
    c += (rand(floor(uv * grid) + uTime) - 0.5) * 0.08 + band * rand(vec2(floor(uv.x * grid.x), uTime)) * 0.5;
  } else if (uMode == 4) {
    // Old film: sepia, grain, flicker, dark corners, scratches and dust.
    vec3 s = tex(uv);
    float g = luma(s);
    c = vec3(g * 1.07, g * 0.88, g * 0.66) + 0.04;
    float frame = floor(uTime * 24.0);
    c *= 0.92 + 0.08 * rand(vec2(frame, 1.0));
    c += (rand(floor(uv * grid) + frame) - 0.5) * 0.12;
    float sx = rand(vec2(floor(uTime * 8.0), 3.0));
    if (abs(uv.x - sx) < px.x * 1.2 && rand(vec2(floor(uTime * 8.0), 7.0)) > 0.4) c += 0.25;
    if (rand(floor(uv * grid / 3.0) + frame) > 0.9995) c *= 0.2;
    c *= vignette(uv, 2.6);
  } else if (uMode == 5) {
    // 70s colour film: warm, very saturated, lifted blacks, a touch of green in the shadows.
    c = tex(uv);
    c = pow(c, vec3(0.88, 0.97, 1.12));
    c = saturate3(c, 1.45);
    c = 0.07 + c * 0.88 + vec3(-0.01, 0.025, -0.02) * (1.0 - luma(c));
    c *= vignette(uv, 1.2);
  } else if (uMode == 6) {
    // Old game console: big pixels in four shades of green.
    float cell = max(2.0, floor(uSize.y / 144.0));
    vec2 q = (floor(uv * uSize / cell) + 0.5) * cell / uSize;
    float g = luma(tex(q));
    g = floor(clamp(g * 1.1, 0.0, 0.999) * 4.0);
    c = g < 1.0 ? vec3(0.06, 0.22, 0.06) : (g < 2.0 ? vec3(0.19, 0.38, 0.19) : (g < 3.0 ? vec3(0.55, 0.67, 0.06) : vec3(0.61, 0.74, 0.06)));
  } else {
    c = tex(uv);
  }
  gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
"""
}
