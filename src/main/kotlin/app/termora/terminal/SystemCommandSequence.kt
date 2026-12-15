package app.termora.terminal

class SystemCommandSequence {
    companion object {
        private const val MAX_COMMAND_LENGTH = 16 * 1024 * 1024
    }

    private var isTerminated = false
    private var lastWasEsc = false
    private val command = StringBuilder()
    private var terminator: String = ControlCharacters.BEL.toString()

    /**
     * @return 返回 true 表示处理完毕
     */
    fun process(c: Char): Boolean {

        if (isTerminated) {
            throw UnsupportedOperationException("Cannot be processed, call the reset method")
        }

        if (c == ControlCharacters.CAN || c == ControlCharacters.SUB) {
            command.clear()
            lastWasEsc = false
            isTerminated = true
            return true
        }

        if (c == ControlCharacters.BEL || c == ControlCharacters.ST) {
            terminator = c.toString()
            lastWasEsc = false
            isTerminated = true
            return true
        }

        if (c == '\\' && lastWasEsc) {
            if (command.isNotEmpty() && command[command.lastIndex] == ControlCharacters.ESC) {
                command.deleteAt(command.lastIndex)
            }
            terminator = "${ControlCharacters.ESC}\\"
            lastWasEsc = false
            isTerminated = true
            return true
        }

        lastWasEsc = c == ControlCharacters.ESC
        if (command.length < MAX_COMMAND_LENGTH) {
            command.append(c)
        }

        return false
    }

    fun getCommand(): String {
        return command.toString()
    }

    fun getTerminator(): String {
        return terminator
    }

    fun reset() {
        isTerminated = false
        lastWasEsc = false
        command.clear()
        terminator = ControlCharacters.BEL.toString()
    }
}
