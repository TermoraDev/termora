package app.termora.terminal

import org.slf4j.LoggerFactory
import kotlin.math.max

open class CursorModelImpl(private val terminal: Terminal) : CursorModel {


    /**
     * [DataKey.AlternateScreenBuffer]
     */
    private var screenPosition = Position(x = 1, y = 1)

    private var position = Position(x = 1, y = 1)

    private val alternateModel: CursorModel by lazy {
        object : CursorModelImpl(terminal) {
            override fun getPosition(): Position {
                return screenPosition
            }

            override fun move(row: Int, col: Int) {
                terminal.getDocument().getScreenTerminalLineBuffer().pendingWrap = false
                screenPosition = Position(x = max(col, 1), y = max(row, 1))
            }

            override fun getAlternateScreenBufferCursorModel(): CursorModel {
                return this
            }

            override fun getNonAlternateScreenBufferCursorModel(): CursorModel {
                return this@CursorModelImpl.getNonAlternateScreenBufferCursorModel()
            }
        }
    }

    private val nonAlternateModel: CursorModel by lazy {
        object : CursorModelImpl(terminal) {
            override fun getPosition(): Position {
                return position
            }

            override fun move(row: Int, col: Int) {
                terminal.getDocument().getTerminalLineBuffer().pendingWrap = false
                position = Position(x = max(col, 1), y = max(row, 1))
            }

            override fun getAlternateScreenBufferCursorModel(): CursorModel {
                return this@CursorModelImpl.getAlternateScreenBufferCursorModel()
            }

            override fun getNonAlternateScreenBufferCursorModel(): CursorModel {
                return this
            }
        }
    }

    companion object {
        private val log = LoggerFactory.getLogger(CursorModelImpl::class.java)
    }


    override fun getTerminal(): Terminal {
        return terminal
    }

    override fun getPosition(): Position {
        return if (terminal.getTerminalModel().isAlternateScreenBuffer()) screenPosition else position
    }

    override fun getAlternateScreenBufferCursorModel(): CursorModel {
        return alternateModel
    }

    override fun getNonAlternateScreenBufferCursorModel(): CursorModel {
        return nonAlternateModel
    }

    override fun move(move: CursorMove) {
        move(move, 1)
    }

    override fun move(move: CursorMove, count: Int) {
        if (count <= 0) {
            if (log.isErrorEnabled) {
                log.error("Caret move count $count")
            }
        }

        var position = getPosition()
        position = when (move) {
            CursorMove.RowHome -> {
                val left = getTerminal().getTerminalModel().getHorizontalMargin().left
                position.copy(x = if (position.x < left) 1 else left)
            }

            CursorMove.RowEnd -> {
                position.copy(x = (getTerminal().getTerminalModel().getCols() - 1))
            }

            CursorMove.Left -> {
                position.copy(x = position.x - count)
            }

            CursorMove.Right -> {
                position.copy(x = position.x + count)
            }

            CursorMove.Down -> {
                position.copy(y = position.y + count)
            }

            CursorMove.Up -> {
                position.copy(y = position.y - count)
            }
        }

        move(row = position.y, col = position.x)
    }

    override fun move(row: Int, col: Int) {
        val newRow = max(row, 1)
        val newCol = max(col, 1)

        val document = terminal.getDocument()
        if (terminal.getTerminalModel().isAlternateScreenBuffer()) {
            document.getScreenTerminalLineBuffer().pendingWrap = false
            screenPosition = Position(x = newCol, y = newRow)
            if (log.isTraceEnabled) {
                log.trace(
                    "[Alternate Screen Buffer] Move Caret row:$newRow col:$newCol. Max col: ${
                        terminal.getTerminalModel().getCols()
                    }"
                )
            }

        } else {
            document.getTerminalLineBuffer().pendingWrap = false
            val old = position
            position = Position(x = newCol, y = newRow)
            if (log.isTraceEnabled) {
                log.trace(
                    "Move Caret old row:${old.y} col:${old.x} , row:$newRow col:$newCol. Max col: ${
                        terminal.getTerminalModel().getCols()
                    }"
                )
            }
        }
    }

    override fun getStyle(): CursorStyle {
        return terminal.getTerminalModel().getData(DataKey.CursorStyle)
    }

}
