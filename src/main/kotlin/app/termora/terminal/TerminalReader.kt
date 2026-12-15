package app.termora.terminal

import kotlin.math.min

@Suppress("MemberVisibilityCanBePrivate")
class TerminalReader {
    private var data = CharArray(1024)
    private var head = 0
    private var tail = 0
    private var count = 0

    private fun ensureCapacity(minCapacity: Int) {
        if (minCapacity <= data.size) return
        var newCap = data.size
        while (newCap < minCapacity) {
            newCap = newCap shl 1
        }
        val newData = CharArray(newCap)
        if (count > 0) {
            val firstPart = min(count, data.size - head)
            System.arraycopy(data, head, newData, 0, firstPart)
            val remaining = count - firstPart
            if (remaining > 0) {
                System.arraycopy(data, 0, newData, firstPart, remaining)
            }
        }
        data = newData
        head = 0
        tail = count
    }

    fun addLast(char: Char) {
        ensureCapacity(count + 1)
        data[tail] = char
        tail = (tail + 1) and (data.size - 1)
        count++
    }

    fun addFirst(chars: List<Char>) {
        if (chars.isEmpty()) return
        ensureCapacity(count + chars.size)
        for (i in chars.size - 1 downTo 0) {
            head = (head - 1) and (data.size - 1)
            data[head] = chars[i]
            count++
        }
    }

    fun addLast(chars: List<Char>) {
        if (chars.isEmpty()) return
        ensureCapacity(count + chars.size)
        for (i in 0 until chars.size) {
            data[tail] = chars[i]
            tail = (tail + 1) and (data.size - 1)
            count++
        }
    }

    fun addFirst(ch: Char) {
        ensureCapacity(count + 1)
        head = (head - 1) and (data.size - 1)
        data[head] = ch
        count++
    }

    fun addLast(text: String) {
        val len = text.length
        if (len == 0) return
        ensureCapacity(count + len)
        val firstPart = min(len, data.size - tail)
        text.toCharArray(data, tail, 0, firstPart)
        val remaining = len - firstPart
        if (remaining > 0) {
            text.toCharArray(data, 0, firstPart, len)
        }
        tail = (tail + len) and (data.size - 1)
        count += len
    }

    fun read(): Char {
        if (count == 0) throw NoSuchElementException()
        val ch = data[head]
        head = (head + 1) and (data.size - 1)
        count--
        return ch
    }

    fun peek(): Char? {
        return if (count == 0) null else data[head]
    }

    fun isEmpty(): Boolean {
        return count == 0
    }

    fun isNotEmpty(): Boolean {
        return count > 0
    }

    override fun toString(): String {
        val sb = StringBuilder(count)
        val mask = data.size - 1
        for (i in 0 until count) {
            when (val c = data[(head + i) and mask]) {
                ControlCharacters.TAB -> sb.append("TAB")
                ControlCharacters.ESC -> sb.append("ESC")
                ControlCharacters.BEL -> sb.append("BEL")
                ControlCharacters.CR -> sb.append("CR")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    fun clear() {
        head = 0
        tail = 0
        count = 0
    }

}
