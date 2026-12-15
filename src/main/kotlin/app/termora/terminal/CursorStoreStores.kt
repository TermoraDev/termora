package app.termora.terminal

import org.slf4j.LoggerFactory
import kotlin.math.max
import kotlin.math.min

object CursorStoreStores {
    private val log = LoggerFactory.getLogger(CursorStoreStores::class.java)

    private fun saveKey(terminalModel: TerminalModel) =
        if (terminalModel.isAlternateScreenBuffer()) DataKey.AlternateSaveCursor else DataKey.SaveCursor

    internal fun defaultStore() = CursorStore(
        position = Position(1, 1),
        textStyle = TextStyle.Default,
        autoWarpMode = true,
        originMode = false,
        graphicCharacterSet = GraphicCharacterSet(),
        underlineColor = -1
    )

    /** 重置主/备用屏幕两份保存的光标 */
    fun reset(terminalModel: TerminalModel) {
        terminalModel.setData(DataKey.SaveCursor, defaultStore())
        terminalModel.setData(DataKey.AlternateSaveCursor, defaultStore())
    }

    fun restore(terminal: Terminal) {
        val terminalModel = terminal.getTerminalModel()
        val key = saveKey(terminalModel)
        val cursorStore = if (terminalModel.hasData(key)) {
            terminalModel.getData(key)
        } else {
            defaultStore()
        }

        terminalModel.setData(DataKey.OriginMode, cursorStore.originMode)
        terminalModel.setData(DataKey.TextStyle, cursorStore.textStyle)
        terminalModel.setData(DataKey.UnderlineColor, cursorStore.underlineColor)
        if (cursorStore.autoWarpMode != null) {
            terminalModel.setData(DataKey.AutoWrapMode, cursorStore.autoWarpMode)
        }
        // 复制一份，避免之后的 SI/SO、ESC ( 0 修改到已保存的字符集，导致再次 DECRC 恢复错误
        val savedCharset = cursorStore.graphicCharacterSet
        terminalModel.setData(
            DataKey.GraphicCharacterSet,
            savedCharset.copy(characterSets = savedCharset.characterSets.toMutableMap())
        )

        val region = if (terminalModel.isOriginMode()) terminalModel.getScrollingRegion()
        else ScrollingRegion(top = 1, bottom = terminalModel.getRows())
        var y = cursorStore.position.y
        if (y < region.top) {
            y = region.top
        } else if (y > region.bottom) {
            y = region.bottom
        }
        val x = cursorStore.position.x.coerceIn(1, max(1, terminalModel.getCols()))

        terminal.getCursorModel().move(row = y, col = x)

        if (log.isDebugEnabled) {
            log.debug("Restore Cursor (DECRC). $cursorStore")
        }
    }

    fun store(terminal: Terminal) {
        val terminalModel = terminal.getTerminalModel()

        val graphicCharacterSet = terminalModel.getData(DataKey.GraphicCharacterSet)
        // 避免引用
        val characterSets = mutableMapOf<Graphic, CharacterSet>()
        characterSets.putAll(graphicCharacterSet.characterSets)

        val cursorStore = CursorStore(
            position = terminal.getCursorModel().getPosition(),
            textStyle = terminalModel.getData(DataKey.TextStyle),
            autoWarpMode = if (terminalModel.hasData(DataKey.AutoWrapMode)) terminalModel.getData(DataKey.AutoWrapMode) else null,
            originMode = terminalModel.isOriginMode(),
            graphicCharacterSet = graphicCharacterSet.copy(characterSets = characterSets),
            underlineColor = terminalModel.getData(DataKey.UnderlineColor, -1),
        )

        terminalModel.setData(saveKey(terminalModel), cursorStore)

        if (log.isDebugEnabled) {
            log.debug("Save Cursor (DECSC). $cursorStore")
        }
    }
}
