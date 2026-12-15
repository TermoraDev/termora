package app.termora.terminal.panel

import app.termora.terminal.TerminalEvent
import app.termora.terminal.TerminalKeyEvent
import app.termora.terminal.TerminalMouseButton
import app.termora.terminal.TerminalMouseEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent

private fun awtMouseEvent2TerminalMouseButton(event: MouseEvent): TerminalMouseButton {

    if (event is MouseWheelEvent) {
        return if (event.wheelRotation > 0) TerminalMouseButton.ScrollUp else TerminalMouseButton.ScrollDown
    }

    return when (event.button) {
        1 -> TerminalMouseButton.Left
        2 -> TerminalMouseButton.Middle
        3 -> TerminalMouseButton.Right
        else -> TerminalMouseButton.None
    }
}


private fun getModifierKeys(event: InputEvent): Int {
    val mods = event.modifiersEx
    var modifier = 0
    if ((mods and InputEvent.CTRL_DOWN_MASK) != 0) {
        modifier = modifier or TerminalEvent.CTRL_MASK
    }
    if ((mods and InputEvent.SHIFT_DOWN_MASK) != 0) {
        modifier = modifier or TerminalEvent.SHIFT_MASK
    }
    if ((mods and InputEvent.META_DOWN_MASK) != 0) {
        modifier = modifier or TerminalEvent.META_MASK
    }
    if ((mods and InputEvent.ALT_DOWN_MASK) != 0) {
        modifier = modifier or TerminalEvent.ALT_MASK
    }
    if ((mods and InputEvent.ALT_GRAPH_DOWN_MASK) != 0) {
        modifier = modifier or TerminalEvent.ALT_GRAPH_MASK
    }
    return modifier
}

class AWTTerminalMouseEvent(event: MouseEvent) :
    TerminalMouseEvent(awtMouseEvent2TerminalMouseButton(event), event.clickCount, getModifierKeys(event)) {
}

class AWTTerminalKeyEvent(event: KeyEvent) :
    TerminalKeyEvent(event.keyCode, getModifierKeys(event), event.keyChar)
