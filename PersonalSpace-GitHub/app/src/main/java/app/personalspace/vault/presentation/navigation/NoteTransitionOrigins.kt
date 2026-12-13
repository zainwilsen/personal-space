package app.personalspace.vault.presentation.navigation

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown

internal class NoteTransitionOrigins {
    private var pending: Pair<String, Rect>? = null
    fun capture(id: String, bounds: Rect) { pending = id to bounds }
    fun consume(id: String): Rect? {
        val value = pending
        pending = null
        return value?.takeIf { it.first == id }?.second
    }
}

internal val LocalNoteTransitionOrigins = staticCompositionLocalOf<NoteTransitionOrigins?> { null }

private class NoteBounds(var rect: Rect? = null)

internal fun Modifier.noteTransitionSource(id: String?): Modifier = composed {
    val origins = LocalNoteTransitionOrigins.current
    val bounds = remember { NoteBounds() }
    if (id == null || origins == null) this else this
        .onGloballyPositioned { bounds.rect = it.boundsInRoot() }
        .pointerInput(id, origins) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                bounds.rect?.takeIf { it.width > 0f && it.height > 0f }?.let { origins.capture(id, it) }
            }
        }
}
