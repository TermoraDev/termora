package app.termora.terminal

import java.awt.image.BufferedImage
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 纯 JVM Sixel 图像解码器（VT340 / xterm DCS q）。
 * 支持调色板预置与 HLS/RGB 定义、RLE (`!Pn`)、`$`/`-` 光标控制与 `"Pan;Pad;Ph;Pv` 光栅尺寸。
 */
internal object SixelDecoder {
    const val MAX_DIMENSION = 4096
    const val MAX_REGISTERS = 1024

    // DEC VT340 默认 16 色调色板 (0x00RRGGBB)
    private val VT340_DEFAULT_PALETTE = intArrayOf(
        0x000000, // 0: Black
        0x3333CC, // 1: Blue (20,20,80)%
        0xCC2121, // 2: Red (80,13,13)%
        0x33CC33, // 3: Green (20,80,20)%
        0xCC33CC, // 4: Magenta (80,20,80)%
        0x33CCCC, // 5: Cyan (20,80,80)%
        0xCCCC33, // 6: Yellow (80,80,20)%
        0x878787, // 7: Gray 53%
        0x424242, // 8: Gray 26%
        0x545499, // 9: Light Blue (33,33,60)%
        0x994242, // 10: Light Red (60,26,26)%
        0x549954, // 11: Light Green (33,60,33)%
        0x995499, // 12: Light Magenta (60,33,60)%
        0x549999, // 13: Light Cyan (33,60,60)%
        0x999954, // 14: Light Yellow (60,60,33)%
        0xCCCCCC, // 15: White (80,80,80)%
    )

    fun decode(paramPrefix: String, payload: String): BufferedImage? {
        if (payload.isEmpty()) return null

        val headerParams = parseParams(paramPrefix)
        val p2 = headerParams.getOrElse(1) { 0 }
        val transparentBackground = (p2 == 1)

        val palette = IntArray(MAX_REGISTERS)
        for (i in palette.indices) {
            palette[i] = VT340_DEFAULT_PALETTE[i % VT340_DEFAULT_PALETTE.size]
        }

        var currentColor = 0
        var declaredWidth = 0
        var declaredHeight = 0

        var bufW = 64
        var bufH = 64
        var pixels = IntArray(bufW * bufH)

        var x = 0
        var y = 0
        var maxX = 0
        var maxBandY = 0
        var maxLitY = 0
        var repeatCount = 1

        fun ensureCapacity(reqW: Int, reqH: Int) {
            val clampedW = min(MAX_DIMENSION, reqW)
            val clampedH = min(MAX_DIMENSION, reqH)
            if (clampedW <= bufW && clampedH <= bufH) return
            var newW = bufW
            while (newW < clampedW) newW = min(MAX_DIMENSION, max(newW * 2, clampedW))
            var newH = bufH
            while (newH < clampedH) newH = min(MAX_DIMENSION, max(newH * 2, clampedH))
            val next = IntArray(newW * newH)
            for (row in 0 until bufH) {
                System.arraycopy(pixels, row * bufW, next, row * newW, bufW)
            }
            pixels = next
            bufW = newW
            bufH = newH
        }

        fun paintSixelChar(sixChar: Char, count: Int) {
            val bits = sixChar.code - 0x3F
            if (bits == 0 && transparentBackground) {
                val nextX = min(MAX_DIMENSION, x + count)
                if (nextX > maxX) maxX = nextX
                if (y < MAX_DIMENSION) {
                    maxBandY = max(maxBandY, min(MAX_DIMENSION, y + 6))
                }
                x = nextX
                return
            }
            if (y >= MAX_DIMENSION) {
                x = min(MAX_DIMENSION, x + count)
                return
            }
            val startX = x
            val endX = min(MAX_DIMENSION, x + count)
            if (startX >= endX) {
                x = MAX_DIMENSION
                return
            }
            val rowEndY = min(MAX_DIMENSION, y + 6)
            ensureCapacity(endX, rowEndY)
            if (bits != 0) {
                val argb = (0xFF shl 24) or (palette[currentColor] and 0xFFFFFF)
                for (bit in 0 until (rowEndY - y)) {
                    if ((bits and (1 shl bit)) != 0) {
                        val rowOffset = (y + bit) * bufW
                        for (px in startX until endX) {
                            pixels[rowOffset + px] = argb
                        }
                    }
                }
                val highBit = 31 - Integer.numberOfLeadingZeros(bits)
                maxLitY = max(maxLitY, min(MAX_DIMENSION, y + highBit + 1))
            }
            maxX = max(maxX, endX)
            maxBandY = max(maxBandY, rowEndY)
            x = endX
        }

        var i = 0
        val len = payload.length
        while (i < len) {
            val ch = payload[i]
            when {
                ch == '\r' || ch == '\n' -> {
                    i++
                }

                ch == '$' -> {
                    x = 0
                    repeatCount = 1
                    i++
                }

                ch == '-' -> {
                    x = 0
                    y = min(MAX_DIMENSION, y + 6)
                    repeatCount = 1
                    i++
                }

                ch == '!' -> {
                    i++
                    var value = 0
                    var hasDigit = false
                    while (i < len && payload[i] in '0'..'9') {
                        hasDigit = true
                        value = min(MAX_DIMENSION, value * 10 + (payload[i] - '0'))
                        i++
                    }
                    repeatCount = if (hasDigit) max(1, value) else 1
                }

                ch == '#' -> {
                    i++
                    val start = i
                    while (i < len && (payload[i] in '0'..'9' || payload[i] == ';')) {
                        i++
                    }
                    val params = parseParams(payload.substring(start, i))
                    if (params.isNotEmpty()) {
                        val reg = params[0].coerceIn(0, MAX_REGISTERS - 1)
                        currentColor = reg
                        if (params.size >= 5) {
                            val coordSys = params[1]
                            val p1 = params[2]
                            val p2Val = params[3]
                            val p3Val = params[4]
                            palette[reg] = when (coordSys) {
                                1 -> hlsToRgb(p1, p2Val, p3Val)
                                2 -> rgbPercentToRgb(p1, p2Val, p3Val)
                                else -> palette[reg]
                            }
                        }
                    }
                    repeatCount = 1
                }

                ch == '"' -> {
                    i++
                    val start = i
                    while (i < len && (payload[i] in '0'..'9' || payload[i] == ';')) {
                        i++
                    }
                    val params = parseParams(payload.substring(start, i))
                    if (params.size >= 4) {
                        val ph = params[2].coerceIn(0, MAX_DIMENSION)
                        val pv = params[3].coerceIn(0, MAX_DIMENSION)
                        declaredWidth = max(declaredWidth, ph)
                        declaredHeight = max(declaredHeight, pv)
                        if (declaredWidth > 0 && declaredHeight > 0) {
                            ensureCapacity(declaredWidth, declaredHeight)
                        }
                    }
                    repeatCount = 1
                }

                ch in '?'..'~' -> {
                    paintSixelChar(ch, repeatCount)
                    repeatCount = 1
                    i++
                }

                else -> {
                    repeatCount = 1
                    i++
                }
            }
        }

        val finalW = max(declaredWidth, maxX).coerceIn(0, MAX_DIMENSION)
        val rawH = if (declaredHeight > 0) max(declaredHeight, maxLitY) else max(maxLitY, maxBandY)
        val finalH = rawH.coerceIn(0, MAX_DIMENSION)
        if (finalW <= 0 || finalH <= 0) {
            return null
        }
        ensureCapacity(finalW, finalH)

        val bgArgb = if (transparentBackground) 0 else ((0xFF shl 24) or (palette[0] and 0xFFFFFF))
        val out = IntArray(finalW * finalH)
        for (row in 0 until finalH) {
            val srcRow = row * bufW
            val dstRow = row * finalW
            for (col in 0 until finalW) {
                val px = pixels[srcRow + col]
                out[dstRow + col] = if (px == 0) bgArgb else px
            }
        }

        val image = BufferedImage(finalW, finalH, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, finalW, finalH, out, 0, finalW)
        return image
    }

    private fun parseParams(raw: String): IntArray {
        if (raw.isEmpty()) return IntArray(0)
        val parts = raw.split(';')
        val out = IntArray(parts.size)
        for (idx in parts.indices) {
            out[idx] = parts[idx].toIntOrNull() ?: 0
        }
        return out
    }

    private fun rgbPercentToRgb(rPct: Int, gPct: Int, bPct: Int): Int {
        val r = (rPct.coerceIn(0, 100) * 255 + 50) / 100
        val g = (gPct.coerceIn(0, 100) * 255 + 50) / 100
        val b = (bPct.coerceIn(0, 100) * 255 + 50) / 100
        return (r shl 16) or (g shl 8) or b
    }

    /**
     * DEC VT340 HLS 色彩模型 (H: 0..360 且 0=蓝/120=红/240=绿，L/S: 0..100)。
     */
    private fun hlsToRgb(hDeg: Int, lPct: Int, sPct: Int): Int {
        val l = lPct.coerceIn(0, 100) / 100.0
        val s = sPct.coerceIn(0, 100) / 100.0
        if (s == 0.0) {
            val v = (l * 255.0).roundToInt().coerceIn(0, 255)
            return (v shl 16) or (v shl 8) or v
        }
        val stdHue = (((hDeg % 360) + 360) % 360 + 240) % 360
        val c = (1.0 - abs(2.0 * l - 1.0)) * s
        val x = c * (1.0 - abs((stdHue / 60.0) % 2.0 - 1.0))
        val m = l - c / 2.0
        val (rf, gf, bf) = when (stdHue / 60) {
            0 -> Triple(c, x, 0.0)
            1 -> Triple(x, c, 0.0)
            2 -> Triple(0.0, c, x)
            3 -> Triple(0.0, x, c)
            4 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        val r = ((rf + m) * 255.0).roundToInt().coerceIn(0, 255)
        val g = ((gf + m) * 255.0).roundToInt().coerceIn(0, 255)
        val b = ((bf + m) * 255.0).roundToInt().coerceIn(0, 255)
        return (r shl 16) or (g shl 8) or b
    }
}
