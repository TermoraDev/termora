package app.termora.terminal

import app.termora.plugin.internal.AltKeyModifier
import kotlin.reflect.KClass

/**
 * https://invisible-island.net/xterm/ctlseqs/ctlseqs.html
 */
class DataKey<T : Any>(val clazz: KClass<T>) {
    companion object {

        /**
         * Designate G0 Character Set
         * Designate G1 Character Set
         * Designate G2 Character Set
         * Designate G3 Character Set
         */
        val GraphicCharacterSet = DataKey(app.termora.terminal.GraphicCharacterSet::class)

        /**
         * Save Cursor (DECSC), VT100.
         *
         * https://invisible-island.net/xterm/ctlseqs/ctlseqs.html#h4-Controls-beginning-with-ESC:ESC-7.C65
         */
        val SaveCursor = DataKey(CursorStore::class)

        /**
         * 备用屏幕的 Save Cursor（DECSC）。xterm 为主/备用屏幕分别保存光标，
         * 避免全屏程序内的 ESC 7 覆盖 ?1049h 保存的主屏幕光标。
         */
        val AlternateSaveCursor = DataKey(CursorStore::class)

        /**
         * Current Text Style
         */
        val TextStyle = DataKey(app.termora.terminal.TextStyle::class)

        /**
         * Application Cursor Keys (DECCKM)
         */
        val ApplicationCursorKeys = DataKey(Boolean::class)


        /**
         * Designate VT52 mode (DECANM), VT100.
         *
         * https://invisible-island.net/xterm/ctlseqs/ctlseqs.html#h3-VT52-Mode
         */
        val VT52Mode = DataKey(Boolean::class)

        /**
         * Column Mode (DECCOLM)
         */
        val ColumnMode = DataKey(Boolean::class)

        /**
         * Set bracketed paste mode, xterm.
         *
         * https://invisible-island.net/xterm/ctlseqs/ctlseqs.html#h2-Bracketed-Paste-Mode
         */
        val BracketedPasteMode = DataKey(Boolean::class)

        /**
         * Ps = 1 2  ⇒  Start blinking cursor (AT&T 610).
         */
        val StartBlinkingCursor = DataKey(Boolean::class)

        /**
         * OSC Window Title
         */
        val WindowTitle = DataKey(String::class)

        val AllowClipboardWrite = DataKey(Boolean::class)

        /**
         * OSC Icon Title
         */
        val IconTitle = DataKey(String::class)

        /**
         * OSC Workdir
         */
        val Workdir = DataKey(String::class)

        /**
         * OSC 1337 CurrentDir
         *
         * https://iterm2.com/documentation-escape-codes.html
         */
        val CurrentDir = DataKey(String::class)

        /**
         * DEC 私有模式 80：Sixel Display Mode（关闭 Sixel 滚屏，置位时从左上角开始且不越界滚动）
         */
        val SixelDisplayMode = DataKey(Boolean::class)

        /**
         * 私有模式 8452：Sixel 绘制结束后光标停在图像右侧而非下一行行首
         */
        val SixelScrollingLeavesCursorToRight = DataKey(Boolean::class)

        /**
         * true: alternate keypad.
         * false: Normal Keypad (DECKPNM)
         */
        val AlternateKeypad = DataKey(Boolean::class)

        /**
         * Auto-Wrap Mode (DECAWM)
         */
        val AutoWrapMode = DataKey(Boolean::class)

        /**
         *  Ps = 2 5  ⇒  Show cursor (DECTCEM), VT220.
         *
         *  是否显示光标，默认 true
         */
        val ShowCursor = DataKey(Boolean::class)

        /**
         * Allow 80 ⇒  132 mode, xterm.
         */
        val Allow80_132 = DataKey(Boolean::class)

        /**
         * Reverse-wraparound mode (XTREVWRAP), xterm.
         */
        val ReverseWraparoundMode = DataKey(Boolean::class)

        /**
         * Origin Mode (DECOM)
         */
        val OriginMode = DataKey(Boolean::class)

        /**
         * Reverse Video (DECSCNM)
         */
        val ReverseVideo = DataKey(Boolean::class)

        /**
         * Auto-Repeat Keys (DECARM)
         */
        val AutoRepeatKeys = DataKey(Boolean::class)

        /**
         *  1 0 4 9
         *  https://invisible-island.net/xterm/ctlseqs/ctlseqs.html#h2-The-Alternate-Screen-Buffer
         */
        val AlternateScreenBuffer = DataKey(Boolean::class)

        /**
         *  1 0 3 4
         *  https://invisible-island.net/xterm/ctlseqs/ctlseqs.html#h4-Functions-using-CSI-_-ordered-by-the-final-character-lparen-s-rparen:CSI-?-Pm-h:Ps-=-1-0-3-4.1F7F
         */
        val EightBitInput = DataKey(Boolean::class)

        /**
         * Set Scrolling Region [top;bottom] (default = full size of window) (DECSTBM)
         */
        val ScrollingRegion = DataKey(app.termora.terminal.ScrollingRegion::class)

        /**
         * DEC 私有模式 69：左右边距模式 (DECLRMM)
         */
        val LeftRightMarginMode = DataKey(Boolean::class)

        /**
         * 左右水平边距 (DECSLRM, 1-based)
         */
        val HorizontalMargin = DataKey(app.termora.terminal.HorizontalMargin::class)

        /**
         * Smooth (Slow) Scroll (DECSCLM)
         */
        val SmoothScroll = DataKey(Boolean::class)

        /**
         * Insert Mode (IRM).
         */
        val InsertMode = DataKey(Boolean::class)

        /**
         * Automatic Newline (LNM).
         */
        val AutoNewline = DataKey(Boolean::class)

        /**
         * SGR Mouse Mode
         */
        val SGRMouseMode = DataKey(Boolean::class)

        /**
         * Enable UTF-8 Mouse Mode
         */
        val UTF8MouseMode = DataKey(Boolean::class)

        /**
         * Send FocusIn/FocusOut events, xterm.
         *
         * https://invisible-island.net/xterm/ctlseqs/ctlseqs.html#h4-Functions-using-CSI-_-ordered-by-the-final-character-lparen-s-rparen:CSI-?-Pm-h:Ps-=-1-0-0-4.1F7C
         */
        val SendFocusInFocusOutEvents = DataKey(Boolean::class)

        /**
         * Mouse mode
         */
        val MouseMode = DataKey(app.termora.terminal.MouseMode::class)

        /**
         * Ps = 1 0 1 5  ⇒  Enable urxvt Mouse Mode.
         */
        val urxvtMouseMode = DataKey(Boolean::class)

        /**
         * Ps = 1 0 0 7  ⇒  Enable Alternate Scroll Mode.
         */
        val AlternateScrollMode = DataKey(Boolean::class)

        /**
         * CSI Ps SP q Set cursor style (DECSCUSR), VT520.
         */
        val CursorStyle = DataKey(app.termora.terminal.CursorStyle::class)

        /**
         * TerminalWriter
         */
        val TerminalWriter = DataKey(app.termora.terminal.panel.TerminalWriter::class)

        /**
         * [app.termora.plugin.internal.AltKeyModifier]
         */
        val AltModifier = DataKey(AltKeyModifier::class)

        /**
         * 显式下划线颜色（SGR 58/59），-1 表示跟随前景色
         */
        val UnderlineColor = DataKey(Int::class)

        /**
         * 当前激活的 OSC 8 超链接 URI，空字符串表示无激活链接
         */
        val Hyperlink = DataKey(String::class)

        /**
         * DEC 私有模式 2026：同步输出开关
         */
        val SynchronizedOutput = DataKey(Boolean::class)

        /**
         * xterm modifyOtherKeys 等级 (0/1/2)
         */
        val ModifyOtherKeys = DataKey(Int::class)

        /**
         * 当前屏幕激活的 Kitty 键盘协议标志位
         */
        val KittyKeyboardFlags = DataKey(Int::class)

        /**
         * Kitty 键盘协议双缓冲区标志位栈
         */
        val KittyKeyboardStack = DataKey(KittyKeyboardState::class)

        /**
         * DECSCUSR 光标样式编号 (1..6)，用于 DECRQSS 应答
         */
        val CursorStyleCode = DataKey(Int::class)

        /**
         * 单元格像素尺寸（rows=高, cols=宽），用于 XTWINOPS 16t/14t
         */
        val CellSize = DataKey(TerminalSize::class)

        /**
         * 是否允许远程终端读取系统剪贴板 (OSC 52 ? 查询)，出于安全默认关闭
         */
        val AllowClipboardRead = DataKey(Boolean::class)

        /**
         * 动态调色板或基础色变更版本号，用于通知 UI 重绘
         */
        val PaletteChanged = DataKey(Long::class)

        /**
         * OSC 9;4 任务进度条状态
         */
        val Progress = DataKey(TerminalProgress::class)

        /**
         * OSC 133 Shell 语义提示符标记历史
         */
        val SemanticPrompts = DataKey(SemanticPromptTracker::class)

        /**
         * 最近一次 OSC 133 Shell 语义提示符标记
         */
        val LastSemanticPromptMark = DataKey(SemanticPromptMark::class)
    }
}
