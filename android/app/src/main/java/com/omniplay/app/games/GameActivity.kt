package com.omniplay.app.games

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.omniplay.app.model.MediaItem
import com.omniplay.app.ui.theme.OmniPlayTheme
import com.swordfish.libretrodroid.GLRetroView
import com.swordfish.libretrodroid.GLRetroViewData
import com.swordfish.libretrodroid.LibretroDroid
import com.swordfish.libretrodroid.ShaderConfig
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Plays a NES / Super Nintendo game full screen with the libretro emulators, controlled with
 * Bluetooth or USB game controllers (each controller is its own player). Back, the controller's
 * home/menu button, or Select + Start together open the menu: save/load state, the picture look,
 * fast forward, restart, quit. The game's own saves and where you left off are kept per game.
 */
class GameActivity : ComponentActivity() {
    private lateinit var item: MediaItem
    private var retroView: GLRetroView? = null
    private var ready = false
    private val menuOpen = mutableStateOf(false)
    private val message = mutableStateOf<String?>("Loading…")
    private val toast = mutableStateOf<String?>(null)
    private val fastForward = mutableStateOf(false)
    private val look = mutableStateOf(Games.Look.ORIGINAL)
    private val held = mutableSetOf<Int>()
    /** The console being played (sets the on-screen controller's layout). */
    private val system = mutableStateOf<GameSystem?>(null)
    /** The on-screen controller: on by default on touch screens, remembered once changed. */
    private val showPad = mutableStateOf(false)

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        item = Games.pending ?: run { finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        look.value = Games.look(this)
        showPad.value = getSharedPreferences("games", MODE_PRIVATE).getBoolean(
            "virtual_pad", packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_TOUCHSCREEN)
        )

        val gameHost = FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        val overlay = ComposeView(this).apply { setContent { OmniPlayTheme { Overlay() } } }
        setContentView(FrameLayout(this).apply {
            addView(gameHost, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        })

        lifecycleScope.launch {
            if (item.sourceType == com.omniplay.app.model.MediaSourceType.NETWORK) message.value = "Getting the game from the share…"
            val game = runCatching { Games.prepare(this@GameActivity, item) }.getOrElse {
                message.value = it.message ?: "Couldn't open the game."
                return@launch
            }
            message.value = "Loading…"
            system.value = game.system
            val core = game.system.coreFile(this@GameActivity)
            if (!core.exists()) {
                message.value = "The ${game.system.label} emulator is missing from this build of the app."
                return@launch
            }
            val sram = Games.sramFile(this@GameActivity, item).takeIf { it.exists() }?.readBytes()
            val romFile = game.file
            val data = GLRetroViewData(this@GameActivity).apply {
                coreFilePath = core.absolutePath
                gameFilePath = romFile.absolutePath
                systemDirectory = Games.systemDir(this@GameActivity).absolutePath
                savesDirectory = Games.savesDir(this@GameActivity).absolutePath
                saveRAMState = sram
                shader = shaderFor(look.value)
                preferLowLatencyAudio = true
                rumbleEventsEnabled = false
            }
            val view = GLRetroView(this@GameActivity, data).apply {
                isFocusable = true
                isFocusableInTouchMode = true
                // On a phone, a tap opens the menu (these consoles don't use the touch screen).
                setOnTouchListener { _, e -> if (e.action == MotionEvent.ACTION_UP && !showPad.value) openMenu(); true }
            }
            lifecycle.addObserver(view)
            gameHost.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            view.requestFocus()
            retroView = view
            Games.markPlayed(this@GameActivity, item)
            launch {
                view.getGLRetroEvents().collect { event ->
                    if (event is GLRetroView.GLRetroEvents.FrameRendered && !ready) {
                        ready = true
                        message.value = null
                        // Pick up where you left off.
                        val resume = Games.resumeFile(this@GameActivity, item)
                        if (resume.exists() && runCatching { view.unserializeState(resume.readBytes()) }.getOrDefault(false)) {
                            showToast("Continuing where you left off. Restart from the menu.")
                        }
                    }
                }
            }
            launch {
                view.getGLRetroErrors().collect { code ->
                    message.value = when (code) {
                        GLRetroView.ERROR_LOAD_GAME -> "This game file couldn't be loaded (damaged, or not a ${game.system.label} game)."
                        GLRetroView.ERROR_LOAD_LIBRARY -> "The ${game.system.label} emulator couldn't start on this device."
                        GLRetroView.ERROR_GL_NOT_COMPATIBLE -> "This device's graphics can't run the emulator."
                        else -> "The game stopped with an error ($code)."
                    }
                }
            }
            // The game's own save, every minute too (not only when leaving).
            launch {
                while (true) {
                    delay(60_000)
                    saveSram()
                }
            }
        }
    }

    override fun onPause() {
        // Before the emulator pauses with the activity.
        saveProgress()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        // The activity coming back resumes the emulator: keep it paused under the menu.
        if (menuOpen.value) retroView?.post { pauseGame() }
    }

    private fun saveSram() {
        val view = retroView ?: return
        if (!ready) return
        runCatching { Games.sramFile(this, item).writeBytes(view.serializeSRAM()) }
    }

    private fun saveProgress() {
        val view = retroView ?: return
        if (!ready) return
        saveSram()
        runCatching { Games.resumeFile(this, item).writeBytes(view.serializeState()) }
    }

    private fun shaderFor(look: Games.Look): ShaderConfig = when (look) {
        Games.Look.ORIGINAL -> ShaderConfig.Default
        Games.Look.CRT -> ShaderConfig.CRT
        Games.Look.LCD -> ShaderConfig.LCD
        Games.Look.SHARP -> ShaderConfig.Sharp
        Games.Look.SMOOTH -> ShaderConfig.CUT3()
    }

    private fun pauseGame() {
        val view = retroView ?: return
        runCatching { LibretroDroid.pause(); view.onPause() }
    }

    private fun resumeGame() {
        val view = retroView ?: return
        runCatching { LibretroDroid.resume(); view.onResume() }
    }

    private fun openMenu() {
        if (menuOpen.value) return
        held.clear()
        menuOpen.value = true
        pauseGame()
    }

    private fun closeMenu() {
        if (!menuOpen.value) return
        menuOpen.value = false
        resumeGame()
        retroView?.requestFocus()
    }

    private fun showToast(text: String) {
        toast.value = text
        lifecycleScope.launch {
            delay(3_000)
            if (toast.value == text) toast.value = null
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val up = event.action == KeyEvent.ACTION_UP
        if (menuOpen.value) {
            when (code) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BUTTON_START -> {
                    if (up) closeMenu()
                    return true
                }
                // The controller's A button picks the focused menu entry.
                KeyEvent.KEYCODE_BUTTON_A -> return super.dispatchKeyEvent(KeyEvent(event.action, KeyEvent.KEYCODE_DPAD_CENTER))
            }
            return super.dispatchKeyEvent(event)
        }
        // Back (phone / remote), the controller's home or menu button: the menu.
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_BUTTON_MODE || code == KeyEvent.KEYCODE_MENU) {
            if (up) openMenu()
            return true
        }
        // Select + Start together: the menu too.
        if (code == KeyEvent.KEYCODE_BUTTON_SELECT || code == KeyEvent.KEYCODE_BUTTON_START) {
            if (event.action == KeyEvent.ACTION_DOWN) held += code else held -= code
            if (KeyEvent.KEYCODE_BUTTON_SELECT in held && KeyEvent.KEYCODE_BUTTON_START in held) {
                retroView?.let { v ->
                    v.onKeyUp(KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_SELECT))
                    v.onKeyUp(KeyEvent.KEYCODE_BUTTON_START, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_START))
                }
                openMenu()
                return true
            }
        }
        val view = retroView ?: return super.dispatchKeyEvent(event)
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> view.onKeyDown(code, event)
            KeyEvent.ACTION_UP -> view.onKeyUp(code, event)
            else -> super.dispatchKeyEvent(event)
        } || super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        // Sticks and D-pads to the game; under the menu, Android turns them into arrow keys.
        if (!menuOpen.value) retroView?.let { if (it.onGenericMotionEvent(event)) return true }
        return super.dispatchGenericMotionEvent(event)
    }

    @Composable
    private fun Overlay() {
        Box(Modifier.fillMaxSize()) {
            message.value?.let { text ->
                Text(
                    text,
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.align(Alignment.Center).padding(32.dp)
                )
            }
            toast.value?.let { text ->
                Text(
                    text,
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.align(Alignment.TopCenter).padding(16.dp)
                        .background(Color(0xAA000000), RoundedCornerShape(8.dp)).padding(horizontal = 14.dp, vertical = 8.dp)
                )
            }
            val console = system.value
            if (showPad.value && console != null && message.value == null && !menuOpen.value) {
                VirtualPad(
                    console,
                    onButton = { code, pressed ->
                        retroView?.sendKeyEvent(if (pressed) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, code, 0)
                    },
                    onDpad = { x, y -> retroView?.sendMotionEvent(GLRetroView.MOTION_SOURCE_DPAD, x, y, 0) },
                    onMenu = { openMenu() }
                )
            }
            if (menuOpen.value) Menu()
        }
    }

    @Composable
    private fun Menu() {
        val first = remember { FocusRequester() }
        LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
        Box(Modifier.fillMaxSize().background(Color(0xB0000000)), contentAlignment = Alignment.Center) {
            Surface(shape = RoundedCornerShape(16.dp), tonalElevation = 6.dp) {
                Column(
                    Modifier.width(320.dp).padding(20.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(Games.title(item), style = MaterialTheme.typography.titleMedium)
                    Button(onClick = { closeMenu() }, modifier = Modifier.fillMaxWidth().focusRequester(first)) { Text("Resume") }
                    OutlinedButton(onClick = {
                        val view = retroView
                        if (view != null && ready && runCatching { Games.stateFile(this@GameActivity, item).writeBytes(view.serializeState()) }.isSuccess) {
                            showToast("Game saved.")
                        }
                        closeMenu()
                    }, modifier = Modifier.fillMaxWidth()) { Text("Save state") }
                    OutlinedButton(onClick = {
                        val file = Games.stateFile(this@GameActivity, item)
                        val view = retroView
                        if (!file.exists()) showToast("No saved state yet: use Save state first.")
                        else if (view != null && runCatching { view.unserializeState(file.readBytes()) }.getOrDefault(false)) showToast("Saved state loaded.")
                        closeMenu()
                    }, modifier = Modifier.fillMaxWidth()) { Text("Load state") }
                    OutlinedButton(onClick = {
                        val next = Games.Look.entries[(look.value.ordinal + 1) % Games.Look.entries.size]
                        look.value = next
                        Games.setLook(this@GameActivity, next)
                        retroView?.shader = shaderFor(next)
                    }, modifier = Modifier.fillMaxWidth()) { Text("Look: ${look.value.label}") }
                    OutlinedButton(onClick = {
                        fastForward.value = !fastForward.value
                        retroView?.frameSpeed = if (fastForward.value) 2 else 1
                    }, modifier = Modifier.fillMaxWidth()) { Text("Fast forward: ${if (fastForward.value) "On" else "Off"}") }
                    OutlinedButton(onClick = {
                        showPad.value = !showPad.value
                        getSharedPreferences("games", MODE_PRIVATE).edit().putBoolean("virtual_pad", showPad.value).apply()
                    }, modifier = Modifier.fillMaxWidth()) { Text("On-screen controller: ${if (showPad.value) "On" else "Off"}") }
                    OutlinedButton(onClick = {
                        retroView?.reset()
                        Games.resumeFile(this@GameActivity, item).delete()
                        closeMenu()
                    }, modifier = Modifier.fillMaxWidth()) { Text("Restart game") }
                    OutlinedButton(onClick = {
                        saveProgress()
                        finish()
                    }, modifier = Modifier.fillMaxWidth()) { Text("Quit") }
                    Text(
                        "Back, the controller's home button, or Select + Start opens this menu. Each controller is its own player.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}
