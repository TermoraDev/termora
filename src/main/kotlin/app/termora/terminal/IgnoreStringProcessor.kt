package app.termora.terminal

internal class IgnoreStringProcessor : Processor {
    private var escaped = false

    override fun process(ch: Char): ProcessorState {
        if (escaped) {
            escaped = false
            if (ch == '\\') {
                return TerminalState.READY
            }
        }
        if (ch == ControlCharacters.ESC) {
            escaped = true
            return TerminalState.IGNORE_STRING
        }
        if (ch == ControlCharacters.ST || ch == ControlCharacters.CAN || ch == ControlCharacters.SUB) {
            return TerminalState.READY
        }
        return TerminalState.IGNORE_STRING
    }
}
