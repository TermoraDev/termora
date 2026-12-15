package app.termora.terminal

class KittyKeyboardState {
    companion object {
        const val SUPPORTED_FLAGS = 1
    }

    private val main = ArrayDeque<Int>()
    private val alt = ArrayDeque<Int>()

    private fun stack(alternateScreen: Boolean): ArrayDeque<Int> {
        return if (alternateScreen) alt else main
    }

    fun current(alternateScreen: Boolean): Int {
        return stack(alternateScreen).lastOrNull() ?: 0
    }

    fun push(alternateScreen: Boolean, flags: Int) {
        val s = stack(alternateScreen)
        if (s.size >= 16) {
            s.removeFirst()
        }
        s.addLast(flags and SUPPORTED_FLAGS)
    }

    fun pop(alternateScreen: Boolean, count: Int) {
        val s = stack(alternateScreen)
        val n = count.coerceAtLeast(1)
        repeat(minOf(n, s.size)) {
            s.removeLast()
        }
    }

    fun set(alternateScreen: Boolean, flags: Int, mode: Int) {
        val s = stack(alternateScreen)
        val cur = s.lastOrNull() ?: 0
        val cleanFlags = flags and SUPPORTED_FLAGS
        val updated = when (mode) {
            2 -> cur or cleanFlags
            3 -> cur and cleanFlags.inv()
            else -> cleanFlags
        }
        if (s.isEmpty()) {
            s.addLast(updated)
        } else {
            s[s.lastIndex] = updated
        }
    }

    fun reset(alternateScreen: Boolean) {
        stack(alternateScreen).clear()
    }

    fun resetAll() {
        main.clear()
        alt.clear()
    }
}
