package com.weifurry.spotfurry.presentation.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs

// Decide once after slop. Never claim a vertical pager drag or Wear's right-swipe dismissal.
internal fun isMenuDirection(dx: Float, dy: Float): Boolean = -dx > abs(dy) * 1.3f

internal fun opensSongMenu(dx: Float, dy: Float, width: Int): Boolean =
    width > 0 && isMenuDirection(dx, dy) && -dx >= width * .20f

internal enum class MenuDrag { Pending, PassThrough, Captured, Open }

internal fun menuDrag(
    previous: MenuDrag, dx: Float, dy: Float, slop: Float, width: Int, released: Boolean
): MenuDrag {
    if (previous == MenuDrag.PassThrough || previous == MenuDrag.Open) return previous
    if (previous == MenuDrag.Pending) {
        if (dx * dx + dy * dy <= slop * slop) return if (released) MenuDrag.PassThrough else MenuDrag.Pending
        if (!isMenuDirection(dx, dy)) return MenuDrag.PassThrough
    }
    return if (released && opensSongMenu(dx, dy, width)) MenuDrag.Open else MenuDrag.Captured
}

@Composable
internal fun Modifier.songMenuSwipe(enabled: Boolean, onOpen: () -> Unit): Modifier {
    if (!enabled) return this
    val open by rememberUpdatedState(onOpen)
    return pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var drag = MenuDrag.Pending
            while (true) {
                // Claim a decisive swipe before a child button can interpret UP as a tap.
                val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                if (change.id != down.id || change.isConsumed) break
                val delta = change.position - down.position
                val released = change.changedToUpIgnoreConsumed()
                drag = menuDrag(drag, delta.x, delta.y, viewConfiguration.touchSlop, size.width, released)
                if (drag == MenuDrag.PassThrough) break
                if (drag != MenuDrag.Pending) change.consume()
                if (drag == MenuDrag.Open) open()
                if (released) break
            }
        }
    }
}
