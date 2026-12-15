package app.termora.terminal.panel

import app.termora.*
import app.termora.actions.DataProvider
import app.termora.actions.DataProviderSupport
import app.termora.actions.DataProviders
import app.termora.database.DatabaseManager
import app.termora.plugin.internal.ssh.SSHTerminalTab
import app.termora.terminal.panel.vw.*
import com.formdev.flatlaf.FlatClientProperties
import com.formdev.flatlaf.util.SystemInfo
import org.apache.commons.lang3.ArrayUtils
import org.apache.commons.lang3.StringUtils
import org.apache.commons.lang3.SystemUtils
import java.awt.*
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetDropEvent
import java.awt.event.*
import java.awt.font.TextHitInfo
import java.awt.im.InputMethodRequests
import java.io.File
import java.text.AttributedCharacterIterator
import java.text.AttributedString
import java.text.BreakIterator
import java.text.CharacterIterator
import javax.swing.*
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import app.termora.terminal.Terminal
import app.termora.terminal.DataKey
import app.termora.terminal.Position
import app.termora.terminal.TerminalColor
import app.termora.terminal.CharBuffer
import app.termora.terminal.TextStyle
import app.termora.terminal.mk_wcwidth
import app.termora.terminal.MouseMode
import app.termora.terminal.reportsMouse
import app.termora.terminal.DataListener
import app.termora.terminal.TerminalSize
import app.termora.terminal.ScrollingModel
import app.termora.terminal.SoftHyphen
import app.termora.terminal.ControlCharacters
import app.termora.terminal.PtyInputRejected
import app.termora.terminal.TerminalPaste

class TerminalPanel @JvmOverloads constructor(
    val tab: TerminalTab?,
    val terminal: Terminal,
    private val writer: TerminalWriter,
    private val fitTerminalToPanel: Boolean = true,
) :
    JPanel(BorderLayout()), DataProvider, Disposable, VisualWindowManager {

    companion object {
        val Debug = DataKey(Boolean::class)
        val Finding = DataKey(Boolean::class)
        val Focused = DataKey(Boolean::class)
        val SelectCopy = DataKey(Boolean::class)
        val FocusMode = DataKey(Boolean::class)
    }

    /**
     * 内边距
     */
    var padding = Insets(4, 4, 4, 4)
        set(value) {
            field = value
            repaintImmediate()
        }

    private val disposable = Disposer.newDisposable()
    private val myOwner get() = SwingUtilities.getWindowAncestor(this)
    private val properties get() = DatabaseManager.getInstance().properties
    private val terminalBlink = TerminalBlink(terminal)
    private val terminalFindPanel = TerminalFindPanel(this, terminal)
    private val floatingToolbar = FloatingToolbarPanel()
    private val terminalDisplay = TerminalDisplay(this, terminal, terminalBlink)
    private val layeredPane = TerminalLayeredPane()
    private var visualWindows = emptyArray<VisualWindow>()
    private val terminalPreviewDialog = TerminalPreviewDialog()

    val scrollBar = TerminalScrollBar(this, terminalFindPanel, terminal)
    var enableFloatingToolbar = true
        set(value) {
            field = value
            if (value) {
                layeredPane.add(floatingToolbar, JLayeredPane.POPUP_LAYER as Any)
            } else {
                layeredPane.remove(floatingToolbar)
            }
        }

    val dataProviderSupport = DataProviderSupport()


    /**
     * 键盘事件
     */
    private val actions = mutableListOf(
        TerminalWindowsCopyAction(),
        TerminalWindowsPasteAction(),
    )


    /**
     * 调试模式
     */
    var debug: Boolean
        get() = terminal.getTerminalModel().getData(Debug, false)
        set(value) = terminal.getTerminalModel().setData(Debug, value)

    /**
     * 是否显示查找标记
     */
    var findMap = true

    /**
     * 修改大小时是否提示
     */
    var resizeToast = true


    /**
     * Toast 总开关
     */
    var showToast = true

    /**
     * 是否支持文件拖拽
     */
    var dropFiles = false


    init {
        initView()
        initEvents()
    }


    private fun initView() {

        writer.onMounted(this)

        isFocusable = true
        isRequestFocusEnabled = true
        focusTraversalKeysEnabled = false


        enableEvents(AWTEvent.KEY_EVENT_MASK or AWTEvent.INPUT_METHOD_EVENT_MASK)
        enableInputMethods(true)

        scrollBar.minimum = 0
        scrollBar.maximum = 0
        scrollBar.value = 0
        scrollBar.unitIncrement = 1
        scrollBar.blockIncrement = 1
        background = Color.black

        layeredPane.add(terminalDisplay, JLayeredPane.DEFAULT_LAYER as Any)
        layeredPane.add(terminalFindPanel, JLayeredPane.POPUP_LAYER as Any)
        if (enableFloatingToolbar) {
            layeredPane.add(floatingToolbar, JLayeredPane.POPUP_LAYER as Any)
        }
        add(layeredPane, BorderLayout.CENTER)
        add(scrollBar, BorderLayout.EAST)

        hideFind()


        // DataProviders
        dataProviderSupport.addData(DataProviders.TerminalPanel, this)
        dataProviderSupport.addData(DataProviders.Terminal, terminal)
        dataProviderSupport.addData(DataProviders.TerminalWriter, writer)
        dataProviderSupport.addData(FloatingToolbarPanel.FloatingToolbar, floatingToolbar)
    }

    private fun initEvents() {

        this.addKeyListener(TerminalPanelKeyAdapter(this, terminal, writer))

        this.addFocusListener(object : FocusAdapter() {
            override fun focusLost(e: FocusEvent) {
                terminal.getTerminalModel().setData(Focused, false)
                repaintImmediate()
                hidePreview()
                if (terminal.getTerminalModel().getData(DataKey.SendFocusInFocusOutEvents, false)) {
                    writer.write(
                        TerminalWriter.WriteRequest.fromReply(
                            "${ControlCharacters.ESC}[O".toByteArray(writer.getCharset())
                        )
                    )
                }
            }

            override fun focusGained(e: FocusEvent) {
                terminal.getTerminalModel().setData(Focused, true)
                repaintImmediate()
                if (terminal.getTerminalModel().getData(DataKey.SendFocusInFocusOutEvents, false)) {
                    writer.write(
                        TerminalWriter.WriteRequest.fromReply(
                            "${ControlCharacters.ESC}[I".toByteArray(writer.getCharset())
                        )
                    )
                }
            }
        })
        if (fitTerminalToPanel) {
            this.addComponentListener(TerminalPanelComponentAdapter(this, terminalDisplay, terminal, writer))
        }

        // 选中相关
        val mouseAdapter = TerminalPanelMouseSelectionAdapter(this, terminal)
        this.addMouseListener(mouseAdapter)
        this.addMouseMotionListener(mouseAdapter)

        // 超链接
        val hyperlinkAdapter = TerminalPanelMouseHyperlinkAdapter(this, terminalDisplay, terminal)
        this.addMouseListener(hyperlinkAdapter)
        this.addMouseMotionListener(hyperlinkAdapter)

        // 鼠标跟踪
        val trackingAdapter = TerminalPanelMouseTrackingAdapter(this, terminal, writer)
        this.addMouseListener(trackingAdapter)
        this.addMouseMotionListener(trackingAdapter)
        this.addMouseWheelListener(trackingAdapter)

        // 悬浮工具栏
        val floatingToolBarAdapter = TerminalPanelMouseFloatingToolBarAdapter(this, terminalDisplay)
        this.addMouseMotionListener(floatingToolBarAdapter)
        this.addMouseListener(floatingToolBarAdapter)

        // 滚动相关
        this.addMouseWheelListener(object : MouseWheelListener {
            override fun mouseWheelMoved(e: MouseWheelEvent) {
                val mouseMode = terminal.getTerminalModel()
                    .getData(DataKey.MouseMode, MouseMode.MOUSE_REPORTING_NONE)
                // 应用跟踪鼠标时滚轮交给跟踪适配器发送；按住 Shift 则绕过跟踪，滚动回滚历史（与 xterm 一致）
                if (mouseMode.reportsMouse && !e.isShiftDown) {
                    return
                }

                if (terminal.getScrollingModel().canVerticalScroll().not()) {
                    return
                }

                if (isShowingPreview()) {
                    return
                }

                val unitsToScroll = e.unitsToScroll
                if (unitsToScroll == 0 || abs(e.preciseWheelRotation) < 0.01) {
                    return
                }
                val value = scrollBar.value + unitsToScroll
                scrollBar.value = value
                terminal.getScrollingModel().scrollTo(value)
            }
        })

        // 监听数据变动然后动态渲染
        val repaintListener = TerminalPanelRepaintListener(this)
        Disposer.register(this, repaintListener)
        terminal.getTerminalModel().addDataListener(repaintListener)
        terminal.getTerminalModel().addDataListener(object : DataListener {
            override fun onChanged(key: DataKey<*>, data: Any) {
                if (key == ScrollingModel.Scroll) {
                    val scrollingModel = terminal.getScrollingModel()
                    val rows = terminal.getTerminalModel().getRows()
                    val newMax = scrollingModel.getMaxVerticalScrollOffset() + rows
                    val newValue = scrollingModel.getVerticalScrollOffset()
                    if (scrollBar.maximum != newMax || scrollBar.value != newValue || scrollBar.visibleAmount != rows) {
                        scrollBar.setValues(newValue, rows, 0, newMax)
                    }
                }
            }
        })

        scrollBar.addAdjustmentListener { e ->
            if (scrollBar.isVisible && e.valueIsAdjusting) {
                terminal.getScrollingModel().scrollTo(scrollBar.value)
            }
        }

        // 开启拖拽
        enableDropTarget()

        // 监听悬浮工具栏变化，然后重新渲染
        floatingToolbar.addPropertyChangeListener { repaintImmediate() }

        Disposer.register(this, disposable)
    }

    private fun enableDropTarget() {
        dropTarget = object : DropTarget() {
            override fun drop(e: DropTargetDropEvent) {
                if (dropFiles.not()) {
                    return
                }

                e.acceptDrop(DnDConstants.ACTION_LINK)
                if (!e.transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                    return
                }

                val files = (e.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<*>)
                    .filterIsInstance<File>()
                if (files.isEmpty()) {
                    return
                }

                val sb = StringBuilder()
                for (file in files) {
                    sb.append(file.absolutePath).append(StringUtils.SPACE)
                }

                paste(sb.toString())
            }
        }
    }

    fun toast(text: String, duration: Duration = 500.milliseconds) {
        terminalDisplay.toast(text, duration)
    }

    private var lastRejection: String? = null
    private var lastRejectionTime = 0L

    internal fun inputRejected(error: PtyInputRejected, tabs: List<String> = emptyList()) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater { inputRejected(error, tabs) }
            return
        }
        val message = when {
            error.pasting -> I18n.getString("termora.terminal.paste-in-progress")
            error.oversized -> I18n.getString("termora.terminal.input-too-large")
            tabs.isEmpty() -> I18n.getString("termora.terminal.input-busy")
            else -> I18n.getString("termora.terminal.broadcast-busy", tabs.joinToString())
        }
        val now = System.nanoTime()
        if (message == lastRejection && now - lastRejectionTime < 2_000_000_000L) return
        lastRejection = message
        lastRejectionTime = now
        toast(message, 4000.milliseconds)
    }

    fun hideToast() {
        terminalDisplay.hideToast()
    }

    /**
     * XY像素点转坐标点
     */
    fun pointToPosition(point: Point): Position {
        return terminalDisplay.pointToPosition(Point(point.x - padding.left, point.y - padding.top))
    }

    /**
     * XY像素点转视口 1-based 网格坐标
     */
    fun pointToViewportPosition(point: Point): Position {
        return terminalDisplay.pointToViewportPosition(Point(point.x - padding.left, point.y - padding.top))
    }

    fun repaintImmediate() {
        if (terminalDisplay.isShowing) {
            terminalDisplay.repaint()
            scrollBar.repaint()
        }
    }

    internal fun tickBlink(nowNanos: Long) {
        if (!terminalDisplay.isShowing) return
        val model = terminal.getTerminalModel()
        val cursorNeedsRepaint =
            model.getData(Focused, false) &&
                model.getData(DataKey.ShowCursor) &&
                terminalDisplay.inputMethodData.isNoTyping &&
                terminalBlink.tickCursorBlink(nowNanos)
        val textNeedsRepaint = terminalDisplay.hasVisibleBlinkText()
        if (cursorNeedsRepaint || textNeedsRepaint) {
            terminalDisplay.repaint()
        }
    }

    fun getTerminalActions(): List<TerminalPredicateAction> {
        return actions
    }

    fun addTerminalAction(action: TerminalPredicateAction) {
        actions.add(action)
    }

    fun removeTerminalAction(action: TerminalPredicateAction) {
        actions.remove(action)
    }

    fun addTerminalPaintListener(listener: TerminalPaintListener) {
        listenerList.add(TerminalPaintListener::class.java, listener)
    }

    fun removeTerminalPaintListener(listener: TerminalPaintListener) {
        listenerList.remove(TerminalPaintListener::class.java, listener)
    }


    override fun getInputMethodRequests(): InputMethodRequests {
        return MyInputMethodRequests()
    }


    override fun processInputMethodEvent(e: InputMethodEvent) {

        terminalDisplay.inputMethodData = TerminalInputMethodData.Default

        val committedCharacterCount = e.committedCharacterCount
        val attributedCharacterIterator = e.text ?: return

        var c = attributedCharacterIterator.first()
        val sb = StringBuilder()
        while (c != CharacterIterator.DONE) {
            // Hack just like in javax.swing.text.DefaultEditorKit.DefaultKeyTypedAction
            if (c.code >= 0x20 && c.code != 0x7F) {
                sb.append(c)
            }
            c = attributedCharacterIterator.next()
        }

        if (sb.isEmpty()) {
            return
        }

        // 输入法提交
        if (committedCharacterCount > 0) {
            writer.write(
                TerminalWriter.WriteRequest.fromKeyboard(
                    sb.toString().toByteArray(writer.getCharset())
                )
            )
        } else {
            val breakIterator = BreakIterator.getCharacterInstance()
            val chars = mutableListOf<Char>()
            val text = sb.toString()
            breakIterator.setText(text)
            var start = breakIterator.first()
            var end = breakIterator.next()
            val followings = mutableMapOf<Int, Int>()
            while (end != BreakIterator.DONE) {
                val ch = text.substring(start, end)
                chars.addAll(ch.toCharArray().toList())
                if (ch.length == 1 && mk_wcwidth(ch.first()) == 2) {
                    chars.add(Char.SoftHyphen)
                }
                followings[start] = chars.size
                start = end
                end = breakIterator.next()
            }
            // Windows 索引是从 1 开始的
            val charIndex = (e.caret?.charIndex ?: 0) - if (SystemInfo.isWindows) 1 else 0
            terminalDisplay.inputMethodData = TerminalInputMethodData.Default.copy(
                chars = CharBuffer(chars.toCharArray(), TextStyle.Default.underline(true)),
                offset = followings.getOrDefault(charIndex, followings.getOrDefault(charIndex - 1, 0))
            )
        }

    }


    private inner class MyInputMethodRequests : InputMethodRequests {
        private val cursorModel get() = terminal.getCursorModel()

        override fun getTextLocation(e: TextHitInfo?): Rectangle {
            val position = cursorModel.getPosition()
            val rectangle = Rectangle(
                position.x * getAverageCharWidth(),
                position.y * getLineHeight() + if (SystemUtils.IS_OS_WINDOWS) abs(terminalDisplay.getFontMetrics().descent) else 0,
                0, 0
            )
            rectangle.translate(locationOnScreen.x, locationOnScreen.y)
            return rectangle
        }

        override fun getLocationOffset(x: Int, y: Int): TextHitInfo? {
            return null
        }

        override fun getInsertPositionOffset(): Int {
            return 0
        }

        override fun getCommittedText(
            beginIndex: Int,
            endIndex: Int,
            attributes: Array<out AttributedCharacterIterator.Attribute>?
        ): AttributedCharacterIterator {
            return AttributedString(String()).iterator
        }

        override fun getCommittedTextLength(): Int {
            return 0
        }

        override fun cancelLatestCommittedText(attributes: Array<out AttributedCharacterIterator.Attribute>?): AttributedCharacterIterator? {
            return null
        }

        override fun getSelectedText(attributes: Array<out AttributedCharacterIterator.Attribute>?): AttributedCharacterIterator? {
            return null
        }

    }

    override fun dispose() {
        terminalPreviewDialog.dispose()
        Disposer.dispose(terminalBlink)
        Disposer.dispose(floatingToolbar)
    }

    fun getAverageCharWidth(): Int {
        return terminalDisplay.getAverageCharWidth()
    }

    fun getLineHeight(): Int {
        return terminalDisplay.getLineHeight()
    }

    fun showFind() {
        terminalFindPanel.isVisible = true
        terminal.getTerminalModel().setData(Finding, true)
        SwingUtilities.invokeLater { terminalFindPanel.textField.requestFocusInWindow() }
    }

    fun hideFind() {
        terminalFindPanel.isVisible = false
        terminal.getTerminalModel().setData(Finding, false)
        SwingUtilities.invokeLater { requestFocusInWindow() }
    }

    /**
     * 执行粘贴操作
     */
    fun paste(text: String) {
        val bracketed = terminal.getTerminalModel().getData(DataKey.BracketedPasteMode, false)
        // 大段粘贴在后台分块发送，期间锁定本标签页输入（仅 Ctrl+C 可中止）；若被拒收，拒收提示会覆盖此提示
        if (text.length >= TerminalPaste.STREAM_THRESHOLD) {
            toast(I18n.getString("termora.terminal.paste-in-progress"), 3000.milliseconds)
        }
        writer.write(TerminalWriter.WriteRequest.fromPaste(text, writer.getCharset(), bracketed))

        terminal.getScrollingModel().scrollToRow(
            terminal.getDocument().getCurrentTerminalLineBuffer().getBufferCount()
                    + terminal.getCursorModel().getPosition().y
        )

        terminal.getSelectionModel().clearSelection()

    }

    /**
     * 返回选中的文本
     */
    fun copy(): String {
        return terminal.getSelectionModel().getSelectedText()
    }

    fun winSize(): TerminalSize {
        val cols = terminalDisplay.width / getAverageCharWidth()
        val rows = terminalDisplay.height / getLineHeight()
        return TerminalSize(rows, cols)
    }

    override fun paint(g: Graphics) {
        val bgRgb = terminal.getTerminalModel().getColorPalette()
            .getColor(TerminalColor.Basic.BACKGROUND)
        if ((background.rgb and 0xFFFFFF) != (bgRgb and 0xFFFFFF)) {
            background = Color(bgRgb)
        }
        super.paint(g)
    }

    internal fun showPreview(location: Point) {
        if (terminal.getScrollingModel().canVerticalScroll().not()) return

        val lineHeight = terminalDisplay.getLineHeight()
        val size = Dimension(
            terminalDisplay.width + min((terminalDisplay.width * 0.1).toInt(), 50) + (padding.left + padding.right),
            lineHeight * 10 + padding.top + padding.bottom * if (SystemInfo.isWindows_11_orLater) 2 else 1
        )
        val myLocation = Point(
            scrollBar.locationOnScreen.x - (scrollBar.width / 2) - size.width,
            location.y - lineHeight * 2
        )

        // 如果超过了滚动条位置，那么使用最安全的大小
        if (abs(myLocation.x) + size.width > scrollBar.locationOnScreen.x) {
            size.width = terminalDisplay.width
            myLocation.x = scrollBar.locationOnScreen.x - (scrollBar.width / 2) - size.width
        }

        // 如果超出了屏幕底部边界，那么修改弹窗位置
        val rectangle = getUsableDeviceBounds(terminalPreviewDialog.graphicsConfiguration)
        if (abs(myLocation.y) + size.height > rectangle.y + rectangle.height) {
            myLocation.y = location.y + lineHeight * 2 - size.height
        }

        val point = Point(location)
        SwingUtilities.convertPointFromScreen(point, scrollBar)
        val scrollRatio = 1.0 * point.y / scrollBar.height
        val count = max(terminal.getDocument().getLineCount(), terminal.getTerminalModel().getRows())
        val totalHeight = count * lineHeight
        val scrollTop = scrollRatio * totalHeight
        val rowIndex = floor(scrollTop / lineHeight).toInt()

        terminalPreviewDialog.row = rowIndex
        terminalPreviewDialog.size = size
        terminalPreviewDialog.location = myLocation
        terminalPreviewDialog.isVisible = true
    }

    private fun getUsableDeviceBounds(gc: GraphicsConfiguration): Rectangle {
        val bounds = gc.bounds
        val insets = Toolkit.getDefaultToolkit().getScreenInsets(gc)

        bounds.x += insets.left
        bounds.y += insets.top
        bounds.width -= (insets.left + insets.right)
        bounds.height -= (insets.top + insets.bottom)

        return bounds
    }


    internal fun hidePreview() {
        terminalPreviewDialog.isVisible = false
    }

    internal fun isShowingPreview() = terminalPreviewDialog.isVisible

    private inner class TerminalLayeredPane : JLayeredPane() {
        override fun doLayout() {
            val averageCharWidth = getAverageCharWidth()
            synchronized(treeLock) {
                val w = width
                val h = height
                val findPanelHeight = max(terminalFindPanel.preferredSize.height, terminalFindPanel.height)
                for (c in components) {
                    when (c) {
                        terminalDisplay -> {
                            c.setBounds(
                                padding.left,
                                padding.top,
                                w - padding.right - padding.left,
                                h - padding.bottom - padding.top
                            )
                        }

                        terminalFindPanel -> {
                            val width = averageCharWidth * 35
                            c.setBounds(
                                w - width,
                                0,
                                width,
                                findPanelHeight
                            )
                        }

                        floatingToolbar -> {
                            val width = floatingToolbar.preferredSize.width
                            val height = floatingToolbar.preferredSize.height
                            val y = 4
                            c.setBounds(
                                w - width,
                                if (terminalFindPanel.isVisible) findPanelHeight + y else y,
                                width,
                                height
                            )
                        }

                        is VisualWindow -> {
                            var location = c.location
                            val dimension = getDimension()
                            if (location.x > dimension.width) {
                                location = Point(dimension.width - c.preferredSize.width, location.y)
                            }
                            if (location.y > dimension.height) {
                                location = Point(location.x, dimension.height - c.preferredSize.height)
                            }
                            c.setBounds(
                                location.x,
                                location.y,
                                c.width,
                                c.height
                            )
                        }
                    }
                }
            }
        }
    }

    private inner class TerminalPreviewDialog : JDialog() {

        private val terminalPreviewPanel = TerminalPreviewPanel()
        var row
            get() = terminalPreviewPanel.row
            set(value) {
                terminalPreviewPanel.row = value
            }

        init {
            initView()
        }

        override fun setVisible(b: Boolean) {
            if (b) terminalPreviewPanel.repaint()
            super.setVisible(b)
        }


        private fun initView() {
            isAlwaysOnTop = true
            focusableWindowState = false
            defaultCloseOperation = DISPOSE_ON_CLOSE

            if (SystemInfo.isMacOS) {
                rootPane.putClientProperty("apple.awt.windowTitleVisible", false)
                rootPane.putClientProperty("apple.awt.fullWindowContent", true)
                rootPane.putClientProperty("apple.awt.transparentTitleBar", true)
            } else {
                rootPane.putClientProperty(FlatClientProperties.FULL_WINDOW_CONTENT, true)
                rootPane.putClientProperty(FlatClientProperties.TITLE_BAR_HEIGHT, 0)
            }

            val panel = JPanel(BorderLayout())
            panel.border = BorderFactory.createEmptyBorder(
                padding.top, padding.left,
                padding.bottom, padding.right
            )
            panel.add(terminalPreviewPanel, BorderLayout.CENTER)
            rootPane.contentPane = panel


        }

        override fun addNotify() {
            super.addNotify()
            if (SystemInfo.isMacOS) {
                NativeMacLibrary.setControlsVisible(this, false)
            } else {
                rootPane.putClientProperty(FlatClientProperties.TITLE_BAR_SHOW_ICONIFFY, false)
                rootPane.putClientProperty(FlatClientProperties.TITLE_BAR_SHOW_MAXIMIZE, false)
                rootPane.putClientProperty(FlatClientProperties.TITLE_BAR_SHOW_CLOSE, false)
            }

        }
    }

    private inner class TerminalPreviewPanel : JComponent() {
        var row = 0

        private val lineCount get() = terminal.getDocument().getLineCount()
        private val rows = 10
        override fun paint(g: Graphics) {
            if (g !is Graphics2D) return


            var row = this.row
            if (row + rows > lineCount) row = row - (row + rows - lineCount)

            g.save()
            setupAntialiasing(g)
            terminalDisplay.drawCharacters(g, verticalScrollOffset = max(0, row), rows = rows, overflowBreak = true)
            g.restore()
        }
    }

    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> getData(dataKey: DataKey<T>): T? {
        if (dataKey == DataProviders.TerminalTab) {
            if (tab != null) {
                return tab as T
            }
        }
        return dataProviderSupport.getData(dataKey)
    }

    override fun moveToFront(visualWindow: VisualWindow) {
        if (visualWindow.isWindow()) {
            visualWindow.getWindow()?.requestFocus()
            return
        }
        layeredPane.moveToFront(visualWindow.getJComponent())
    }

    override fun getVisualWindows(): Array<VisualWindow> {
        return visualWindows
    }

    override fun addVisualWindow(visualWindow: VisualWindow) {
        visualWindows = ArrayUtils.add(visualWindows, visualWindow)
        layeredPane.add(visualWindow.getJComponent(), JLayeredPane.DRAG_LAYER as Any)
        layeredPane.moveToFront(visualWindow.getJComponent())
    }

    override fun removeVisualWindow(visualWindow: VisualWindow) {
        rebaseVisualWindow(visualWindow)
        visualWindows = ArrayUtils.removeElement(visualWindows, visualWindow)
    }

    override fun rebaseVisualWindow(visualWindow: VisualWindow) {
        layeredPane.remove(visualWindow.getJComponent())
        layeredPane.revalidate()
        layeredPane.repaint()
        requestFocusInWindow()
    }

    @Suppress("CascadeIf")
    override fun resumeVisualWindows(id: String, dataProvider: DataProvider) {
        val windows = properties.getString("VisualWindow.${id}.store") ?: return
        for (name in windows.split(",")) {
            if (name == "NVIDIA-SMI") {
                addVisualWindow(
                    NvidiaSMIVisualWindow(
                        dataProvider.getData(DataProviders.TerminalTab) as SSHTerminalTab,
                        this
                    )
                )
            } else if (name == "SystemInformation") {
                addVisualWindow(
                    SystemInformationVisualWindow(
                        dataProvider.getData(DataProviders.TerminalTab) as SSHTerminalTab,
                        this
                    )
                )
            } else if (name == "Transfer") {
                addVisualWindow(
                    TransferVisualWindow(
                        dataProvider.getData(DataProviders.TerminalTab) as SSHTerminalTab,
                        this
                    )
                )
            } else if (name == "CommandHistory") {
                addVisualWindow(
                    CommandHistoryVisualWindow(
                        dataProvider.getData(DataProviders.TerminalTab) as HostTerminalTab,
                        this
                    )
                )
            }
        }
    }

    override fun storeVisualWindows(id: String) {
        val windows = mutableListOf<String>()
        for (window in getVisualWindows()) {
            if (window is Resumeable) {
                windows.add(window.getWindowName())
            }
        }
        properties.putString("VisualWindow.${id}.store", windows.joinToString(","))
    }

    override fun getDimension(): Dimension {
        return Dimension(
            terminalDisplay.size.width + padding.left + padding.right,
            terminalDisplay.size.height + padding.bottom + padding.top
        )
    }
}
