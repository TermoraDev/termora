package app.termora.terminal

import java.awt.image.BufferedImage
import java.util.concurrent.atomic.AtomicLong

private val terminalImageIdGen = AtomicLong(1L)

internal fun nextTerminalImageId(): Long = terminalImageIdGen.getAndIncrement()

class TerminalImage(
    val id: Long,
    val image: BufferedImage,
)

data class TerminalImageSlice(
    val image: TerminalImage,
    val startCol: Int,
    val colCount: Int,
    val srcY: Int,
    val srcHeight: Int,
    val srcWidth: Int,
)
