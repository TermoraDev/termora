package app.termora.terminal

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

open class ScrollingModelImpl(private val terminal: Terminal) : ScrollingModel {

    protected class ScrollModel(private val terminal: Terminal) {
        var offset = 0
            set(value) {
                field = max(value, 0)
            }

        var stick = true

        /**
         * 允许的最大偏移量，也就是总行数
         */
        val maxVerticalScrollOffset
            get() = terminal.getDocument().getCurrentTerminalLineBuffer()
                .getBufferCount()


    }

    /**
     * [DataKey.AlternateScreenBuffer]
     */
    private val screenModel = ScrollModel(terminal)
    private val scrollModel = ScrollModel(terminal)
    private var batchDepth = 0
    private var pendingScrollEvent = false

    private val alternateView: ScrollingModel by lazy {
        object : ScrollingModelImpl(terminal) {
            override fun getScrollModel(): ScrollModel = screenModel

            override fun getAlternateScreenBufferScrollingModel(): ScrollingModel = this

            override fun getNonAlternateScreenBufferScrollingModel(): ScrollingModel =
                this@ScrollingModelImpl.getNonAlternateScreenBufferScrollingModel()

            override fun notifyScrollChanged(offset: Int) =
                this@ScrollingModelImpl.notifyScrollChanged(offset)
        }
    }

    private val nonAlternateView: ScrollingModel by lazy {
        object : ScrollingModelImpl(terminal) {
            override fun getScrollModel(): ScrollModel = scrollModel

            override fun getAlternateScreenBufferScrollingModel(): ScrollingModel =
                this@ScrollingModelImpl.getAlternateScreenBufferScrollingModel()

            override fun getNonAlternateScreenBufferScrollingModel(): ScrollingModel = this

            override fun notifyScrollChanged(offset: Int) =
                this@ScrollingModelImpl.notifyScrollChanged(offset)
        }
    }


    override fun getTerminal(): Terminal {
        return terminal
    }

    override fun getVerticalScrollOffset(): Int {
        return min(getScrollModel().offset, getMaxVerticalScrollOffset())
    }

    override fun getMaxVerticalScrollOffset(): Int {
        return getScrollModel().maxVerticalScrollOffset
    }

    override fun getAlternateScreenBufferScrollingModel(): ScrollingModel {
        return alternateView
    }

    override fun getNonAlternateScreenBufferScrollingModel(): ScrollingModel {
        return nonAlternateView
    }

    override fun isStick(): Boolean {
        return getScrollModel().stick
    }

    override fun canVerticalScroll(): Boolean {
        return getMaxVerticalScrollOffset() > 0
    }

    protected open fun getScrollModel(): ScrollModel {
        return if (terminal.getTerminalModel().isAlternateScreenBuffer()) screenModel else scrollModel
    }

    internal fun beginBatch() {
        batchDepth++
    }

    internal fun endBatch() {
        if (batchDepth <= 0) return
        batchDepth--
        if (batchDepth == 0 && pendingScrollEvent) {
            pendingScrollEvent = false
            terminal.getTerminalModel().setData(ScrollingModel.Scroll, getVerticalScrollOffset())
        }
    }

    protected open fun notifyScrollChanged(offset: Int) {
        if (batchDepth > 0) {
            pendingScrollEvent = true
        } else {
            terminal.getTerminalModel().setData(ScrollingModel.Scroll, offset)
        }
    }

    override fun scrollTo(offset: Int) {
        val model = getScrollModel()
        val maxVerticalScrollOffset = getMaxVerticalScrollOffset()

        if (offset > maxVerticalScrollOffset) {
            model.offset = maxVerticalScrollOffset
        } else {
            model.offset = offset
        }

        // stick
        model.stick = model.offset == maxVerticalScrollOffset

        // 发布滚动事件
        notifyScrollChanged(model.offset)

    }

    override fun scrollToRow(row: Int) {
        if (isInVisibleArea(row)) {
            return
        }

        val start = getVerticalScrollOffset()
        val end = start + terminal.getTerminalModel().getRows()

        // 向上
        if (row - 1 < start) {
            scrollTo(start - abs(row - start - 1))
        } else {
            scrollTo(start + abs(row - end))
        }

    }

    override fun isInVisibleArea(row: Int): Boolean {
        val rows = terminal.getTerminalModel().getRows()
        val lineCount = max(terminal.getDocument().getLineCount(), rows)
        val offset = max(getVerticalScrollOffset(), 0)
        val end = min(lineCount, offset + rows)
        return row in (offset + 1)..end
    }


}
