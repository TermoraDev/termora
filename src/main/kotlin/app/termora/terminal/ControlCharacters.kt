package app.termora.terminal

interface ControlCharacters {
    companion object {

        /**
         * \a
         */
        const val BEL = 0x07.toChar()

        /**
         * \b
         */
        const val BS = 0x08.toChar()

        /**
         * https://invisible-island.net/xterm/ctlseqs/ctlseqs.html#h4-Single-character-functions:SI.BE1
         */
        const val SI = '\u000F'

        /**
         * https://invisible-island.net/xterm/ctlseqs/ctlseqs.html#h4-Single-character-functions:SO.BE7
         */
        const val SO = '\u000E'

        /**
         * \r
         */
        const val CR = 0x0D.toChar()

        const val ENQ = 0x05.toChar()

        /**
         * \f
         */
        const val FF = 0x0C.toChar()

        /**
         * \n
         */
        const val LF = 0x0A.toChar()

        /**
         * SPACE
         */
        const val SP = ' '

        /**
         * \v
         */
        const val VT = 0x0B.toChar()


        /**
         * \t
         */
        const val TAB = 0x09.toChar()

        /**
         * Cancel / Substitute (CAN/SUB, abort control string)
         */
        const val CAN = 0x18.toChar()
        const val SUB = 0x1A.toChar()

        // C1 (8-bit) control characters (ECMA-48 / xterm)
        const val IND = 0x84.toChar()
        const val NEL = 0x85.toChar()
        const val HTS = 0x88.toChar()
        const val RI = 0x8D.toChar()
        const val SS2 = 0x8E.toChar()
        const val SS3 = 0x8F.toChar()
        const val DCS = 0x90.toChar()
        const val SOS = 0x98.toChar()
        const val CSI = 0x9B.toChar()

        /**
         * \
         */
        const val ST = 0x9c.toChar()
        const val OSC = 0x9D.toChar()
        const val PM = 0x9E.toChar()
        const val APC = 0x9F.toChar()


        const val ESC = 0x1B.toChar()

    }
}
