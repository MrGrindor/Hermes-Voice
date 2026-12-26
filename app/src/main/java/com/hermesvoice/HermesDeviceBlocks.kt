package com.hermesvoice

/** What a character of a reply belongs to. */
internal enum class ReplyPart {
    Text,

    /** An ordinary fenced code block, fences and any block quoted inside it included. */
    Code,

    /** A top-level `hermes-device` action block, fences included. */
    Device,
}

/**
 * The one set of fence rules shared by the action parser, the speech filter and the partial reply.
 *
 * A fence is a run of at least three backticks anywhere in the text; it is closed by the next run
 * at least as long. It is a device block when `hermes-device` (any case, spaces allowed before it)
 * follows the backticks. Such a fence inside an ordinary code block is quoted content, not a block.
 *
 * Works one character at a time: every character is passed on once and in order, as soon as it is
 * known what it belongs to.
 */
internal class HermesFenceScanner {
    private enum class State { Text, OpeningRun, OpeningInfo, Block, AfterCodeBlock }
    private enum class InfoMatch { Undecided, Device, Other }

    private var state = State.Text

    /** Characters whose part is not known yet. */
    private val held = StringBuilder()
    private var runLength = 0
    private var infoMatched = 0

    // The open block.
    private var part = ReplyPart.Code
    private var fenceLength = 0

    /** Fence length of a device block quoted inside the open code block; 0 when not in one. */
    private var quotedFenceLength = 0

    fun accept(ch: Char, emit: (ReplyPart, Char) -> Unit) {
        // Each pass either consumes [ch] or moves to the state that has to look at it.
        while (true) {
            when (state) {
                State.Text -> {
                    if (ch != '`') {
                        emit(ReplyPart.Text, ch)
                        return
                    }
                    runLength = 0
                    state = State.OpeningRun
                }

                State.OpeningRun -> {
                    if (ch == '`') {
                        held.append(ch)
                        runLength++
                        return
                    }
                    if (runLength < MIN_FENCE) {
                        release(ReplyPart.Text, emit)
                        state = State.Text
                    } else {
                        infoMatched = 0
                        state = State.OpeningInfo
                    }
                }

                State.OpeningInfo -> {
                    val match = matchInfo(ch)
                    if (match == InfoMatch.Undecided) {
                        held.append(ch)
                        return
                    }
                    part = if (match == InfoMatch.Device) ReplyPart.Device else ReplyPart.Code
                    fenceLength = runLength
                    quotedFenceLength = 0
                    runLength = 0
                    release(part, emit)
                    state = State.Block
                }

                State.Block -> {
                    if (ch == '`') {
                        runLength++
                        emit(part, ch)
                        return
                    }
                    val run = runLength
                    val inQuoted = quotedFenceLength > 0
                    val closes = run >= if (inQuoted) quotedFenceLength else fenceLength
                    if (!closes || inQuoted) {
                        runLength = 0
                        if (closes) quotedFenceLength = 0
                        emit(part, ch)
                        return
                    }
                    if (part == ReplyPart.Device) {
                        state = State.Text
                    } else {
                        infoMatched = 0
                        state = State.AfterCodeBlock
                    }
                }

                // The run closed the code block, unless it turns out to open a quoted device block.
                State.AfterCodeBlock -> {
                    val match = matchInfo(ch)
                    if (match == InfoMatch.Undecided) {
                        held.append(ch)
                        return
                    }
                    if (match == InfoMatch.Device) {
                        quotedFenceLength = runLength
                        runLength = 0
                        release(ReplyPart.Code, emit)
                        state = State.Block
                    } else {
                        release(ReplyPart.Text, emit)
                        state = State.Text
                    }
                }
            }
        }
    }

    /**
     * Ends the text and passes on what is still held. With [hideOpening], a run of backticks that
     * could still become a fence is dropped instead.
     */
    fun finish(hideOpening: Boolean = false, emit: (ReplyPart, Char) -> Unit) {
        val opening = state == State.OpeningRun || state == State.OpeningInfo
        val heldPart = when {
            !opening || runLength < MIN_FENCE -> ReplyPart.Text
            state == State.OpeningInfo && infoMatched == DEVICE_INFO.length -> ReplyPart.Device
            else -> ReplyPart.Code
        }
        if (opening && hideOpening) held.setLength(0) else release(heldPart, emit)
        state = State.Text
    }

    /**
     * What [finish] would emit right now, without changing any state: the held characters, or null
     * when [hideOpening] would drop them. With [hideOpening] set, only Text is ever returned.
     */
    fun pendingFinish(hideOpening: Boolean = false): String? {
        val opening = state == State.OpeningRun || state == State.OpeningInfo
        return if (opening && hideOpening) null else held.toString()
    }

    private fun release(part: ReplyPart, emit: (ReplyPart, Char) -> Unit) {
        for (ch in held) emit(part, ch)
        held.setLength(0)
    }

    /** Compares the text after a run of backticks with `hermes-device`, one character at a time. */
    private fun matchInfo(ch: Char): InfoMatch = when {
        infoMatched == 0 && (ch == ' ' || ch == '\t') -> InfoMatch.Undecided
        infoMatched == DEVICE_INFO.length ->
            if (ch.isLetterOrDigit() || ch == '-' || ch == '_') InfoMatch.Other else InfoMatch.Device
        ch.lowercaseChar() == DEVICE_INFO[infoMatched] -> {
            infoMatched++
            InfoMatch.Undecided
        }
        else -> InfoMatch.Other
    }

    private companion object {
        const val MIN_FENCE = 3
        const val DEVICE_INFO = "hermes-device"
    }
}

/** A reply split into its visible text and the bodies of its top-level device blocks. */
internal class DeviceBlockSplit(val text: String, val bodies: List<String>)

internal object HermesDeviceBlocks {
    private val OPENING_FENCE = Regex("^`+[ \t]*hermes-device", RegexOption.IGNORE_CASE)
    private val MULTI_NEWLINES = Regex("\n{3,}")

    /**
     * Takes the top-level device blocks out of [raw]. An unterminated block runs to the end of the
     * text. [streaming] also hides trailing backticks that may be the start of a fence.
     */
    fun split(raw: String, streaming: Boolean = false): DeviceBlockSplit {
        val source = raw.replace("\r\n", "\n").replace("\r", "\n")
        val blocks = ArrayList<IntRange>()
        var position = 0
        var blockStart = -1
        val onChar: (ReplyPart, Char) -> Unit = { part, _ ->
            if (part == ReplyPart.Device) {
                if (blockStart < 0) blockStart = position
            } else if (blockStart >= 0) {
                blocks.add(blockStart until position)
                blockStart = -1
            }
            position++
        }
        val scanner = HermesFenceScanner()
        for (ch in source) scanner.accept(ch, onChar)
        scanner.finish(hideOpening = streaming, onChar)
        if (blockStart >= 0) blocks.add(blockStart until position)
        val end = position // less than the source length when an opening was hidden

        val text = StringBuilder()
        appendVisibleText(text, source, blocks, end, kept = 0)
        return DeviceBlockSplit(
            text = collapseNewlines(text.toString()).trim(),
            bodies = blocks.map { source.substring(it).replaceFirst(OPENING_FENCE, "").trimEnd('`').trim() },
        )
    }

    /** The `\n{3,} → \n\n` collapsing [split] applies to the whole text. */
    internal fun collapseNewlines(text: String): String = text.replace(MULTI_NEWLINES, "\n\n")

    /**
     * Appends the visible text of [source] up to [end] to [out], skipping what [blocks] cover (see
     * [cutRange]), starting from [kept]; returns the new kept position.
     */
    internal fun appendVisibleText(
        out: StringBuilder,
        source: CharSequence,
        blocks: List<IntRange>,
        end: Int,
        kept: Int,
    ): Int {
        var k = kept
        for (block in blocks) {
            if (block.last < k) continue
            val cut = cutRange(source, block, end)
            if (cut.first > k) out.append(source, k, cut.first)
            k = maxOf(k, cut.last + 1)
        }
        if (end > k) out.append(source, k, end)
        return k
    }

    /** What to remove with [block]: its lines when nothing else is on them, or one of two spaces. */
    internal fun cutRange(source: CharSequence, block: IntRange, end: Int): IntRange {
        val lineStart = source.lastIndexOf('\n', block.first - 1) + 1
        var next = block.last + 1
        while (next < end && (source[next] == ' ' || source[next] == '\t')) next++
        val ownLines = source.subSequence(lineStart, block.first).isBlank() && (next == end || source[next] == '\n')
        return when {
            ownLines -> lineStart..minOf(next, end - 1)
            next > block.last + 1 && block.first > 0 && source[block.first - 1] == ' ' ->
                block.first..block.last + 1
            else -> block
        }
    }
}
