package com.hermesvoice

/**
 * Incremental [DeviceActionParser.visibleReply]: wraps one [HermesFenceScanner] and builds the
 * visible text of a streaming reply from appended suffixes, so a long reply is not re-copied,
 * re-normalised and re-scanned from the start on every delta.
 *
 * [visible] is exactly `DeviceActionParser.visibleReply` of everything appended so far:
 * `hermes-device` blocks stay hidden (finished or still streaming, fences included), a `\r` at the
 * end of a chunk is held until the next character so a split CRLF normalises the same way, and the
 * same newline collapsing and trimming apply.
 */
internal class VisibleReplyStream {
    private val scanner = HermesFenceScanner()
    /** Normalised text the scanner has emitted; characters it still holds are not in here yet. */
    private val source = StringBuilder()
    private val blocks = mutableListOf<IntRange>()
    private var openStart = -1
    private var heldCr = false
    /** Rendered visible text of source[0..flushed). */
    private val out = StringBuilder()
    private var flushed = 0
    private var nextBlock = 0
    private var outWsTail = 0
    private var outNewlinesTail = 0

    /** Feeds the next chunk of the reply; pass only the new suffix of the accumulated text. */
    fun append(chunk: String) {
        var i = 0
        while (i < chunk.length) {
            val c = chunk[i++]
            if (heldCr) {
                heldCr = false
                feed('\n') // the held \r becomes \n, unless this char is the \n of a CRLF
                if (c == '\n') continue
            }
            if (c == '\r') heldCr = true else feed(c)
        }
        flush()
    }

    /** The visible text of everything appended so far. */
    fun visible(): String {
        flush()
        var pending = ""
        if (heldCr) pending += '\n'
        scanner.pendingFinish(hideOpening = true)?.let { pending += it }
        val tail = StringBuilder(source.length - flushed + pending.length)
        tail.append(source, flushed, source.length)
        tail.append(pending)
        val tailBlocks = ArrayList<IntRange>()
        for (i in nextBlock until blocks.size) {
            tailBlocks.add((blocks[i].first - flushed)..(blocks[i].last - flushed))
        }
        if (openStart >= 0) tailBlocks.add((openStart - flushed) until (source.length - flushed))
        val rendered = StringBuilder()
        HermesDeviceBlocks.appendVisibleText(rendered, tail, tailBlocks, tail.length, kept = 0)
        var text = HermesDeviceBlocks.collapseNewlines(rendered.toString())
        if (out.isEmpty()) return text.trim()
        // A newline run may span the flushed/tail boundary; collapse it to two.
        val lead = text.takeWhile { it == '\n' }.length
        if (outNewlinesTail + lead > 2) text = text.substring(outNewlinesTail + lead - 2)
        return if (text.any { !it.isWhitespace() }) {
            out.toString() + text.trimEnd()
        } else {
            out.substring(0, out.length - outWsTail)
        }
    }

    private fun feed(ch: Char) {
        scanner.accept(ch) { part, emitted ->
            source.append(emitted)
            if (part == ReplyPart.Device) {
                if (openStart < 0) openStart = source.length - 1
            } else if (openStart >= 0) {
                blocks.add(openStart until source.length - 1)
                openStart = -1
            }
        }
    }

    /**
     * Renders as much of [source] into [out] as no future device block can reach back into: past
     * settled blocks' cuts, and up to the start of a line that is still all blank (a block opening
     * there would take its whole line with it).
     */
    private fun flush() {
        val end = source.length
        while (nextBlock < blocks.size && settled(blocks[nextBlock], end)) {
            val cut = HermesDeviceBlocks.cutRange(source, blocks[nextBlock], end)
            appendRange(flushed, cut.first)
            flushed = maxOf(flushed, cut.last + 1)
            nextBlock++
        }
        var target = end
        if (openStart >= 0) target = minOf(target, safeStart(openStart))
        if (nextBlock < blocks.size) target = minOf(target, safeStart(blocks[nextBlock].first))
        val lineStart = source.lastIndexOf('\n') + 1
        if (isBlankRange(lineStart, end)) target = minOf(target, lineStart)
        if (target > flushed) {
            appendRange(flushed, target)
            flushed = target
        }
    }

    /** Appends source[from..to) to [out] with the leading trim and the \n{3,} collapse applied. */
    private fun appendRange(from: Int, to: Int) {
        for (i in from until to) {
            val c = source[i]
            when {
                out.isEmpty() && c.isWhitespace() -> Unit
                c == '\n' && outNewlinesTail == 2 -> Unit
                else -> {
                    out.append(c)
                    if (c.isWhitespace()) {
                        outWsTail++
                        outNewlinesTail = if (c == '\n') outNewlinesTail + 1 else 0
                    } else {
                        outWsTail = 0
                        outNewlinesTail = 0
                    }
                }
            }
        }
    }

    /** A closed block is settled once a non-space character after it is known, which fixes its cut. */
    private fun settled(block: IntRange, end: Int): Boolean {
        for (i in block.last + 1 until end) {
            if (source[i] != ' ' && source[i] != '\t') return true
        }
        return false
    }

    /** How far flushing may go before [blockFirst]: to its line start when only blanks precede it there. */
    private fun safeStart(blockFirst: Int): Int {
        val lineStart = source.lastIndexOf('\n', blockFirst - 1) + 1
        return if (isBlankRange(lineStart, blockFirst)) lineStart else blockFirst
    }

    private fun isBlankRange(from: Int, to: Int): Boolean {
        for (i in from until to) {
            if (!source[i].isWhitespace()) return false
        }
        return true
    }
}
