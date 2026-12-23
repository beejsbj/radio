package dev.burooj.cockpitradio.termux

private const val BYTE_MASK = 0xFF
private const val CONTINUATION_MASK = 0xC0
private const val CONTINUATION_BITS = 0x80
private const val TWO_BYTE_MASK = 0xE0
private const val TWO_BYTE_LEAD = 0xC0
private const val THREE_BYTE_MASK = 0xF0
private const val THREE_BYTE_LEAD = 0xE0
private const val FOUR_BYTE_MASK = 0xF8
private const val FOUR_BYTE_LEAD = 0xF0
private const val THREE_BYTES = 3
private const val FOUR_BYTES = 4

/**
 * Bounded head+tail UTF-8-safe output buffer matching the shape and semantics of `ShellOutputBuffer`.
 * Keeps the start and end of output when total bytes exceed [capacityBytes], reporting how many middle
 * bytes were skipped via [TermuxOutputChunk.droppedBytes].
 */
class TermuxOutputBuffer(
    capacityBytes: Int,
) {
    private val headCapacity = capacityBytes / 2
    private val tailCapacity = capacityBytes - headCapacity
    private var head = ByteArray(0)
    private var headLength = 0
    private var tail = ByteArray(0)
    private var tailStart = 0
    private var tailLength = 0
    private var total = 0L

    @Synchronized
    fun append(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ) {
        if (length <= 0) return
        val toHead = minOf(length, headCapacity - headLength)
        if (toHead > 0) {
            head = grow(head, headLength + toHead, headCapacity)
            System.arraycopy(bytes, offset, head, headLength, toHead)
            headLength += toHead
        }
        appendTail(bytes, offset + toHead, offset + length)
        total += length
    }

    @Synchronized
    fun totalBytes(): Long = total

    @Synchronized
    fun read(
        fromOffset: Long,
        maxBytes: Int,
        growing: Boolean,
    ): TermuxOutputChunk {
        require(fromOffset in 0..total) { "offset $fromOffset is outside 0..$total" }
        val tailFirst = total - tailLength
        val gap = tailFirst > headLength
        // On overflow, trim incomplete UTF-8 at both retention boundaries so neither head end
        // nor tail start produces replacement characters, and advance the cursor across dropped bytes.
        val validHeadEnd = if (gap) completeUtf8PrefixLength(copyRange(0L, headLength.toLong())) else headLength
        val validTailStart =
            if (gap) {
                val tailPrefixLen = minOf(tailLength, FOUR_BYTES)
                tailFirst + leadingUtf8ContinuationCount(copyRange(tailFirst, tailFirst + tailPrefixLen))
            } else {
                tailFirst
            }
        val start =
            if (gap && fromOffset >= validHeadEnd && fromOffset < validTailStart) {
                validTailStart
            } else {
                fromOffset
            }
        val regionEnd = if (gap && start < validHeadEnd) validHeadEnd.toLong() else total
        val end = minOf(regionEnd, start + maxBytes)
        val bytes = copyRange(start, end)
        val trim = end < regionEnd || (end == total && growing)
        val size = if (trim) completeUtf8PrefixLength(bytes) else bytes.size
        return TermuxOutputChunk(
            text = String(bytes, 0, size, Charsets.UTF_8),
            startOffset = start,
            nextOffset = start + size,
            droppedBytes = start - fromOffset,
            totalBytes = total,
        )
    }

    private fun appendTail(
        bytes: ByteArray,
        from: Int,
        until: Int,
    ) {
        var index = from
        while (index < until) {
            if (tailLength < tailCapacity) {
                tail = grow(tail, minOf(tailCapacity, tailLength + (until - index)), tailCapacity)
            }
            val writeIndex = (tailStart + tailLength) % tailCapacity
            val count = minOf(until - index, tailCapacity - writeIndex)
            System.arraycopy(bytes, index, tail, writeIndex, count)
            val overflow = maxOf(0, tailLength + count - tailCapacity)
            tailLength = minOf(tailCapacity, tailLength + count)
            tailStart = (tailStart + overflow) % tailCapacity
            index += count
        }
    }

    private fun grow(
        array: ByteArray,
        required: Int,
        cap: Int,
    ): ByteArray = if (array.size >= required) array else array.copyOf(minOf(cap, maxOf(required, array.size * 2)))

    private fun copyRange(
        start: Long,
        end: Long,
    ): ByteArray {
        val out = ByteArray((end - start).toInt())
        val fromHead = (minOf(end, headLength.toLong()) - start).coerceAtLeast(0).toInt()
        if (fromHead > 0) System.arraycopy(head, start.toInt(), out, 0, fromHead)
        if (fromHead < out.size) copyFromTail(maxOf(start, headLength.toLong()), out, fromHead)
        return out
    }

    private fun copyFromTail(
        offset: Long,
        out: ByteArray,
        at: Int,
    ) {
        val first = ((tailStart + (offset - (total - tailLength))) % tailCapacity).toInt()
        val count = out.size - at
        val firstPart = minOf(count, tailCapacity - first)
        System.arraycopy(tail, first, out, at, firstPart)
        System.arraycopy(tail, 0, out, at + firstPart, count - firstPart)
    }
}

/**
 * Returns the length of the longest prefix of [bytes] that does not cut off a multi-byte UTF-8 sequence.
 */
internal fun completeUtf8PrefixLength(bytes: ByteArray): Int {
    var lead = bytes.size - 1
    while (lead >= 0 && bytes.size - lead < FOUR_BYTES && isUtf8Continuation(bytes[lead])) lead--
    if (lead < 0) return bytes.size
    return if (lead + utf8SequenceLength(bytes[lead]) > bytes.size) lead else bytes.size
}

private fun leadingUtf8ContinuationCount(bytes: ByteArray): Int {
    var i = 0
    while (i < bytes.size && isUtf8Continuation(bytes[i])) i++
    return i
}

private fun isUtf8Continuation(byte: Byte): Boolean = (byte.toInt() and CONTINUATION_MASK) == CONTINUATION_BITS

private fun utf8SequenceLength(byte: Byte): Int {
    val value = byte.toInt() and BYTE_MASK
    return when {
        (value and TWO_BYTE_MASK) == TWO_BYTE_LEAD -> 2
        (value and THREE_BYTE_MASK) == THREE_BYTE_LEAD -> THREE_BYTES
        (value and FOUR_BYTE_MASK) == FOUR_BYTE_LEAD -> FOUR_BYTES
        else -> 1
    }
}
