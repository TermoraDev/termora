package app.termora.terminal

enum class TerminalProgressState {
    HIDDEN,
    NORMAL,
    ERROR,
    INDETERMINATE,
    PAUSED,
}

data class TerminalProgress(
    val state: TerminalProgressState,
    val progress: Int,
) {
    companion object {
        val None = TerminalProgress(TerminalProgressState.HIDDEN, 0)
    }
}
