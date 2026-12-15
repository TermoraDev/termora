package app.termora.terminal.panel

import org.slf4j.LoggerFactory
import java.awt.Point
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import javax.swing.SwingUtilities
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.truncate
import app.termora.terminal.Terminal
import app.termora.terminal.DataKey
import app.termora.terminal.Position
import app.termora.terminal.MouseMode
import app.termora.terminal.reportsMouse
import app.termora.terminal.TerminalKeyEvent
import app.termora.terminal.TerminalMouseButton
import app.termora.terminal.TerminalMouseEvent
import app.termora.terminal.ControlCharacters
import app.termora.terminal.isAlternateScreenBuffer

class TerminalPanelMouseTrackingAdapter internal constructor(
    private val terminal: Terminal,
    private val writer: TerminalWriter,
    private val pointToViewportPosition: (Point) -> Position,
) : MouseAdapter() {

    constructor(
        terminalPanel: TerminalPanel,
        terminal: Terminal,
        writer: TerminalWriter,
    ) : this(terminal, writer, terminalPanel::pointToViewportPosition)

    companion object {
        private val log = LoggerFactory.getLogger(TerminalPanelMouseTrackingAdapter::class.java)
    }

    private val terminalModel get() = terminal.getTerminalModel()
    private val mouseMode get() = terminalModel.getData(DataKey.MouseMode, MouseMode.MOUSE_REPORTING_NONE)
    private val isNotMouseTracking get() = !mouseMode.reportsMouse
    private val isUrxvtMouseMode get() = terminalModel.getData(DataKey.urxvtMouseMode, false)
    private val isUTF8MouseMode get() = terminalModel.getData(DataKey.UTF8MouseMode, false)
    private val isSGRMouseMode get() = terminalModel.getData(DataKey.SGRMouseMode, false)
    private val shouldSendMouseData get() = mouseMode.reportsMouse

    private var pressedButton: TerminalMouseButton = TerminalMouseButton.None
    private var lastMotionPos: Position? = null
    private var shiftBypassing = false
    private var wheelAccumulator = 0.0

    private fun xtermModifiers(event: TerminalMouseEvent): Int {
        var mod = 0
        if (event.isShiftDown) mod = mod or 4
        if (event.isAltDown || event.isMetaDown) mod = mod or 8
        if (event.isCtrlDown) mod = mod or 16
        return mod
    }

    override fun mousePressed(e: MouseEvent) {
        if (isNotMouseTracking) {
            return
        }
        if (e.isShiftDown) {
            shiftBypassing = true
            return
        }
        shiftBypassing = false
        val event = AWTTerminalMouseEvent(e)
        if (event.button == TerminalMouseButton.None) {
            return
        }
        val pos = pointToViewportPosition(e.point)
        pressedButton = event.button
        lastMotionPos = pos
        if (shouldSendMouseData) {
            mouseReport(event.button.code or xtermModifiers(event), pos.x, pos.y, isRelease = false)
        }
    }

    override fun mouseReleased(e: MouseEvent) {
        if (shiftBypassing) {
            shiftBypassing = false
            pressedButton = TerminalMouseButton.None
            lastMotionPos = null
            return
        }
        val event = AWTTerminalMouseEvent(e)
        val btn = if (event.button != TerminalMouseButton.None) event.button else pressedButton
        pressedButton = TerminalMouseButton.None
        lastMotionPos = null

        if (isNotMouseTracking || btn == TerminalMouseButton.None) {
            return
        }
        if (shouldSendMouseData) {
            val pos = pointToViewportPosition(e.point)
            mouseReport(btn.code or xtermModifiers(event), pos.x, pos.y, isRelease = true)
        }
    }

    override fun mouseDragged(e: MouseEvent) {
        if (isNotMouseTracking || shiftBypassing) {
            return
        }
        if (mouseMode != MouseMode.MOUSE_REPORTING_BUTTON_MOTION && mouseMode != MouseMode.MOUSE_REPORTING_ALL_MOTION) {
            return
        }
        val btn = when {
            SwingUtilities.isLeftMouseButton(e) -> TerminalMouseButton.Left
            SwingUtilities.isMiddleMouseButton(e) -> TerminalMouseButton.Middle
            SwingUtilities.isRightMouseButton(e) -> TerminalMouseButton.Right
            else -> pressedButton
        }
        if (btn == TerminalMouseButton.None) {
            return
        }
        val pos = pointToViewportPosition(e.point)
        if (pos == lastMotionPos) {
            return
        }
        lastMotionPos = pos
        mouseReport(btn.code or 32 or xtermModifiers(AWTTerminalMouseEvent(e)), pos.x, pos.y, isRelease = false)
    }

    override fun mouseMoved(e: MouseEvent) {
        if (mouseMode == MouseMode.MOUSE_REPORTING_ALL_MOTION) {
            val pos = pointToViewportPosition(e.point)
            if (pos == lastMotionPos) {
                return
            }
            lastMotionPos = pos
            mouseReport(3 or 32 or xtermModifiers(AWTTerminalMouseEvent(e)), pos.x, pos.y, isRelease = false)
        }
    }

    override fun mouseWheelMoved(e: MouseWheelEvent) {
        if (e.isShiftDown) {
            return
        }
        val steps = if (e.wheelRotation != 0) {
            wheelAccumulator = 0.0
            e.wheelRotation
        } else {
            wheelAccumulator += e.preciseWheelRotation
            val whole = truncate(wheelAccumulator).toInt()
            wheelAccumulator -= whole
            whole
        }
        if (steps == 0) {
            return
        }

        if (shouldSendMouseData) {
            val baseCode = if (steps < 0) 64 else 65
            val cb = baseCode or xtermModifiers(AWTTerminalMouseEvent(e))
            val pos = pointToViewportPosition(e.point)
            repeat(abs(steps)) {
                mouseReport(cb, pos.x, pos.y, isRelease = false)
            }
            return
        }

        if (terminalModel.isAlternateScreenBuffer() && terminalModel.getData(DataKey.AlternateScrollMode, true)) {
            val count = max(1, if (e.unitsToScroll != 0) abs(e.unitsToScroll) else abs(steps) * 3)
            val encode = terminal.getKeyEncoder()
                .encode(TerminalKeyEvent(if (steps < 0) KeyEvent.VK_UP else KeyEvent.VK_DOWN))
            if (encode.isBlank()) return
            val bytes = encode.toByteArray(writer.getCharset())
            for (i in 0 until count) {
                writer.write(TerminalWriter.WriteRequest.fromReply(bytes))
            }
        }
    }

    private fun mouseReport(
        cb: Int,
        x: Int,
        y: Int,
        isRelease: Boolean = false,
    ) {
        val sb = StringBuilder()
        var charset = Charsets.UTF_8

        if (isSGRMouseMode) {
            sb.append(ControlCharacters.ESC).append("[<")
                .append(cb).append(';').append(x).append(';')
                .append(y).append(if (isRelease) 'm' else 'M')
        } else if (isUrxvtMouseMode) {
            val rawCb = if (isRelease) ((cb and 3.inv()) or 3) else cb
            sb.append(ControlCharacters.ESC).append('[')
                .append(32 + rawCb).append(';').append(x).append(';').append(y).append('M')
        } else if (isUTF8MouseMode) {
            if (x > 2015 || y > 2015) {
                return
            }
            val rawCb = if (isRelease) ((cb and 3.inv()) or 3) else cb
            sb.append(ControlCharacters.ESC).append("[M")
                .append((32 + rawCb).toChar()).append((32 + x).toChar())
                .append((32 + y).toChar())
        } else {
            if (x > 223 || y > 223) {
                return
            }
            val rawCb = if (isRelease) ((cb and 3.inv()) or 3) else cb
            charset = Charsets.ISO_8859_1
            sb.append(ControlCharacters.ESC).append("[M")
                .append((32 + rawCb).toChar()).append((32 + x).toChar()).append((32 + y).toChar())
        }

        writer.write(TerminalWriter.WriteRequest.fromReply(sb.toString().toByteArray(charset)))

        if (log.isTraceEnabled) {
            log.trace("Send ESC{}", sb.substring(1))
        }
    }

}
