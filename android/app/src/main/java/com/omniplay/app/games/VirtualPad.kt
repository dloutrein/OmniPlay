package com.omniplay.app.games

import android.view.KeyEvent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

private val Face = Color(0x55FFFFFF)
private val FacePressed = Color(0x99FFFFFF)
private val Edge = Color(0x88FFFFFF)
private val Label = Color(0xDDFFFFFF)

/**
 * On-screen controller over the game, laid out like the console's own pad: a cross on the left,
 * Select / Start in the middle, and on the right B / A (NES) or the X Y A B diamond with L and R
 * shoulders (Super Nintendo). Several fingers at once work (move and jump).
 *
 * [onButton] gets Android's gamepad key codes named after the Nintendo labels (KEYCODE_BUTTON_A is
 * the console's A); [onDpad] gets the cross as x / y from -1 to 1 (up = -1).
 */
@Composable
fun VirtualPad(system: GameSystem, onButton: (keyCode: Int, pressed: Boolean) -> Unit, onDpad: (x: Float, y: Float) -> Unit, onMenu: () -> Unit) {
    Box(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp)) {
        DPad(Modifier.align(Alignment.BottomStart).size(150.dp), onDpad)
        Row(Modifier.align(Alignment.BottomCenter), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            PillButton("SELECT") { onButton(KeyEvent.KEYCODE_BUTTON_SELECT, it) }
            PillButton("START") { onButton(KeyEvent.KEYCODE_BUTTON_START, it) }
        }
        // The game menu (save, look, quit…).
        PadButton(
            "☰", Modifier.align(Alignment.TopCenter).size(40.dp), CircleShape, fontSize = 18
        ) { pressed -> if (!pressed) onMenu() }
        if (system == GameSystem.SNES) {
            PadButton("L", Modifier.align(Alignment.TopStart).width(96.dp).height(40.dp), RoundedCornerShape(12.dp)) { onButton(KeyEvent.KEYCODE_BUTTON_L1, it) }
            PadButton("R", Modifier.align(Alignment.TopEnd).width(96.dp).height(40.dp), RoundedCornerShape(12.dp)) { onButton(KeyEvent.KEYCODE_BUTTON_R1, it) }
            // The Super Nintendo diamond: X top, A right, B bottom, Y left.
            Box(Modifier.align(Alignment.BottomEnd).size(170.dp)) {
                FaceButton("X", Alignment.TopCenter) { onButton(KeyEvent.KEYCODE_BUTTON_X, it) }
                FaceButton("A", Alignment.CenterEnd) { onButton(KeyEvent.KEYCODE_BUTTON_A, it) }
                FaceButton("B", Alignment.BottomCenter) { onButton(KeyEvent.KEYCODE_BUTTON_B, it) }
                FaceButton("Y", Alignment.CenterStart) { onButton(KeyEvent.KEYCODE_BUTTON_Y, it) }
            }
        } else {
            // NES: B then A, slightly staggered like the original pad.
            Row(Modifier.align(Alignment.BottomEnd).padding(bottom = 20.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                PadButton("B", Modifier.size(64.dp).offset(y = 12.dp), CircleShape) { onButton(KeyEvent.KEYCODE_BUTTON_B, it) }
                PadButton("A", Modifier.size(64.dp), CircleShape) { onButton(KeyEvent.KEYCODE_BUTTON_A, it) }
            }
        }
    }
}

@Composable
private fun BoxScope.FaceButton(label: String, alignment: Alignment, onPress: (Boolean) -> Unit) {
    PadButton(label, Modifier.align(alignment).size(58.dp), CircleShape, onPress = onPress)
}

@Composable
private fun PillButton(label: String, onPress: (Boolean) -> Unit) {
    PadButton(label, Modifier.width(72.dp).height(28.dp), RoundedCornerShape(50), fontSize = 11, onPress = onPress)
}

/** A button that reports pressed when a finger goes down on it and released when it lifts. */
@Composable
private fun PadButton(label: String, modifier: Modifier, shape: Shape, fontSize: Int = 20, onPress: (Boolean) -> Unit) {
    var pressed by remember { mutableStateOf(false) }
    Box(
        modifier
            .background(if (pressed) FacePressed else Face, shape)
            .border(1.5.dp, Edge, shape)
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false).consume()
                    pressed = true
                    onPress(true)
                    // Until this finger (and any other on the button) lifts.
                    do {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                    pressed = false
                    onPress(false)
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = Label, fontSize = fontSize.sp, fontWeight = FontWeight.Bold)
    }
}

/** The cross: eight directions from where the finger is relative to its centre; sliding works. */
@Composable
private fun DPad(modifier: Modifier, onDpad: (Float, Float) -> Unit) {
    var direction by remember { mutableStateOf(Offset.Zero) }
    fun update(position: Offset, size: Size) {
        val dx = position.x - size.width / 2f
        val dy = position.y - size.height / 2f
        val next = if (hypot(dx, dy) < size.minDimension * 0.12f) Offset.Zero else {
            // Snap to the nearest of 8 directions.
            val angle = Math.round(atan2(dy, dx) / (Math.PI / 4)).toDouble() * (Math.PI / 4)
            val x = cos(angle).let { if (abs(it) < 0.3) 0f else Math.signum(it).toFloat() }
            val y = sin(angle).let { if (abs(it) < 0.3) 0f else Math.signum(it).toFloat() }
            Offset(x, y)
        }
        if (next != direction) {
            direction = next
            onDpad(next.x, next.y)
        }
    }
    Canvas(
        modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                down.consume()
                val area = Size(this.size.width.toFloat(), this.size.height.toFloat())
                update(down.position, area)
                val id = down.id
                while (true) {
                    val event = awaitPointerEvent()
                    val change = event.changes.firstOrNull { it.id == id } ?: break
                    change.consume()
                    if (!change.pressed) break
                    update(change.position, area)
                }
                if (direction != Offset.Zero) {
                    direction = Offset.Zero
                    onDpad(0f, 0f)
                }
            }
        }
    ) {
        val arm = size.minDimension / 3f
        val c = Offset(size.width / 2f, size.height / 2f)
        val armColor = { dx: Float, dy: Float -> if (direction.x == dx && dx != 0f || direction.y == dy && dy != 0f) FacePressed else Face }
        // Centre, then the four arms (lit when pressed, diagonals light two).
        drawRect(Face, topLeft = Offset(c.x - arm / 2, c.y - arm / 2), size = Size(arm, arm))
        drawRect(armColor(0f, -1f), topLeft = Offset(c.x - arm / 2, c.y - arm * 1.5f), size = Size(arm, arm))
        drawRect(armColor(0f, 1f), topLeft = Offset(c.x - arm / 2, c.y + arm / 2), size = Size(arm, arm))
        drawRect(armColor(-1f, 0f), topLeft = Offset(c.x - arm * 1.5f, c.y - arm / 2), size = Size(arm, arm))
        drawRect(armColor(1f, 0f), topLeft = Offset(c.x + arm / 2, c.y - arm / 2), size = Size(arm, arm))
    }
}

/** For callers that want the pad's size. */
val VirtualPadHeight: Dp = 170.dp
