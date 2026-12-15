package app.termora.terminal

enum class MouseMode {
    MOUSE_REPORTING_NONE,
    MOUSE_REPORTING_NORMAL,
    MOUSE_REPORTING_HILITE,
    MOUSE_REPORTING_BUTTON_MOTION,
    MOUSE_REPORTING_ALL_MOTION,
}

/**
 * 是否真正向 PTY 发送鼠标报告。MOUSE_REPORTING_HILITE（DECSET 1001）需要应用配合高亮跟踪，
 * 本终端不实现，按未跟踪处理，避免滚轮与选择被禁用却又不发送任何报告。
 */
val MouseMode.reportsMouse: Boolean
    get() = this == MouseMode.MOUSE_REPORTING_NORMAL ||
            this == MouseMode.MOUSE_REPORTING_BUTTON_MOTION ||
            this == MouseMode.MOUSE_REPORTING_ALL_MOTION
