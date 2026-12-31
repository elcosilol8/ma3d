package dev.ma3d.editor.gui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import dev.ma3d.editor.KeyChord

/**
 * Translates a Compose key event into the editor's [KeyChord] model and
 * dispatches it. Returns true when consumed. Text fields consume their own
 * keys first (this handler sits on the root's bubble phase), so typing
 * `w`/`e`/`r` in a field never switches tools.
 */
public fun handleKeyEvent(
    state: EditorGuiState,
    host: EditorHost,
    event: KeyEvent,
): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    val chord = keyEventToChord(event) ?: return false
    val action = EditorAction.forChord(chord)
    if (action != null) {
        dispatchAction(state, host, action)
        return true
    }
    return state.handleChord(chord)
}

/** Maps a Compose [KeyEvent] to a [KeyChord], or null for modifier-only keys. */
public fun keyEventToChord(event: KeyEvent): KeyChord? {
    val keyName = composeKeyName(event.key) ?: return null
    return KeyChord(
        key = keyName,
        ctrl = event.isCtrlPressed || event.isMetaPressed,
        shift = event.isShiftPressed,
        alt = event.isAltPressed,
    )
}

/** Stable key token for a Compose [Key] (`a`, `delete`, `arrowup`, `f2`). */
public fun composeKeyName(key: Key): String? = composeKeyNames[key]

private val composeKeyNames: Map<Key, String> =
    mapOf(
        Key.A to "a",
        Key.B to "b",
        Key.C to "c",
        Key.D to "d",
        Key.E to "e",
        Key.F to "f",
        Key.G to "g",
        Key.H to "h",
        Key.I to "i",
        Key.J to "j",
        Key.K to "k",
        Key.L to "l",
        Key.M to "m",
        Key.N to "n",
        Key.O to "o",
        Key.P to "p",
        Key.Q to "q",
        Key.R to "r",
        Key.S to "s",
        Key.T to "t",
        Key.U to "u",
        Key.V to "v",
        Key.W to "w",
        Key.X to "x",
        Key.Y to "y",
        Key.Z to "z",
        Key.Zero to "0",
        Key.One to "1",
        Key.Two to "2",
        Key.Three to "3",
        Key.Four to "4",
        Key.Five to "5",
        Key.Six to "6",
        Key.Seven to "7",
        Key.Eight to "8",
        Key.Nine to "9",
        Key.Delete to "delete",
        Key.Backspace to "backspace",
        Key.Escape to "escape",
        Key.Enter to "enter",
        Key.Spacebar to "space",
        Key.Tab to "tab",
        Key.DirectionUp to "arrowup",
        Key.DirectionDown to "arrowdown",
        Key.DirectionLeft to "arrowleft",
        Key.DirectionRight to "arrowright",
        Key.PageUp to "pageup",
        Key.PageDown to "pagedown",
        Key.MoveHome to "home",
        Key.MoveEnd to "end",
        Key.Period to ".",
        Key.Comma to ",",
        Key.Minus to "-",
        Key.Equals to "=",
        Key.F1 to "f1",
        Key.F2 to "f2",
        Key.F3 to "f3",
        Key.F4 to "f4",
        Key.F5 to "f5",
        Key.F6 to "f6",
        Key.F7 to "f7",
        Key.F8 to "f8",
        Key.F9 to "f9",
        Key.F10 to "f10",
        Key.F11 to "f11",
        Key.F12 to "f12",
    )
