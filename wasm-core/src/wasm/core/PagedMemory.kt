package io.heapy.kwasm

import io.heapy.kwasm.MemoryInstance.Companion.STORAGE_BLOCK_BYTES as BLOCK_SIZE

/**
 * Sparse, ordered page ranges. A missing page reads as zero. A uniform run can describe
 * a large fill without allocating a byte array per page. Partial writes materialize only
 * the affected pages. Frozen pages survive detached capture via copy on write.
 */
internal class PagedMemory {
    private class Span(
        val first: Long,
        val end: Long,
        val fill: Byte,
        var data: ByteArray? = null,
        var frozen: Boolean = false,
    )

    private val spans = mutableListOf<Span>()
    var capacity: Long = 0
        private set

    /** First range with end > page, possibly after a hole. */
    private fun locate(page: Long): Int {
        var low = 0
        var high = spans.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (page < spans[mid].end) high = mid else low = mid + 1
        }
        return low
    }

    // Cache only materialized pages. A uniform run can split on a distant write.
    private var hot: Array<Span?>? = null

    private fun slot(page: Long): Int = ((page * 0x9e37_79b9_7f4a_7c15uL.toLong()) ushr 54).toInt()

    private fun span(page: Long): Span? {
        val index = slot(page)
        val cached = hot?.get(index)
        if (cached != null && cached.first == page) return cached
        val found = spans.getOrNull(locate(page)) ?: return null
        if (found.first > page) return null
        if (found.data != null) {
            val pages = hot ?: arrayOfNulls<Span>(1024).also { hot = it }
            pages[index] = found
        }
        return found
    }

    /** Replace whole pages, splitting uniform ranges on either side. */
    private fun replace(first: Long, end: Long, fill: Byte, data: ByteArray? = null) {
        var index = locate(first)
        val old = spans.getOrNull(index)
        val stop = locate(end - 1)
        val last = spans.getOrNull(stop)
        val limit = if (last != null && last.first < end) stop + 1 else stop
        for (i in index until limit) {
            val removed = spans[i]
            if (removed.data != null) {
                val slot = slot(removed.first)
                if (hot?.get(slot) === removed) hot?.set(slot, null)
                capacity--
            }
        }
        if (index < limit) spans.subList(index, limit).clear()
        if (old != null && old.first < first) spans.add(index++, Span(old.first, first, old.fill))
        if (last != null && last.first < end && last.end > end) spans.add(index, Span(end, last.end, last.fill))
        if (data != null) {
            spans.add(index, Span(first, end, 0, data))
            capacity++
        } else if (fill != 0.toByte()) {
            val left = spans.getOrNull(index - 1)
            val right = spans.getOrNull(index)
            val mergeLeft = left != null && left.end == first && left.fill == fill
            val mergeRight = right != null && right.first == end && right.fill == fill
            val from = if (mergeLeft) spans.removeAt(--index).first else first
            val to = if (mergeRight) spans.removeAt(index).end else end
            spans.add(index, Span(from, to, fill))
        }
    }

    private fun writable(page: Long): ByteArray {
        val span = span(page)
        val data = span?.data
        if (data != null) {
            if (!span.frozen) return data
            val copy = data.copyOf()
            span.data = copy
            span.frozen = false
            return copy
        }
        val value = span?.fill ?: 0.toByte()
        val bytes = ByteArray(BLOCK_SIZE)
        if (value != 0.toByte()) bytes.fill(value)
        replace(page, page + 1, 0, bytes)
        return bytes
    }

    fun loadByte(addr: Long): Int {
        val span = span(addr / BLOCK_SIZE) ?: return 0
        return (span.data?.get(offset(addr)) ?: span.fill).toInt() and 255
    }

    fun load(addr: Long, width: Int): Long {
        val at = offset(addr)
        if (at <= BLOCK_SIZE - width) {
            val source = span(addr / BLOCK_SIZE) ?: return 0
            val data = source.data
            if (data == null) {
                val word = (source.fill.toLong() and 255) * 0x0101_0101_0101_0101L
                return word ushr (64 - width * 8)
            }
            return when (width) {
                2 -> data.readHalfWord(at).toLong()
                4 -> data.readWord(at).toLong()
                else -> data.readDoubleWord(at)
            }
        }
        var word = 0L
        for (i in 0 until width) word = word or (loadByte(addr + i).toLong() shl (8 * i))
        return word
    }

    fun store(addr: Long, width: Int, bits: Long) {
        val at = offset(addr)
        if (at <= BLOCK_SIZE - width) {
            val data = writable(addr / BLOCK_SIZE)
            when (width) {
                1 -> data[at] = bits.toByte()
                2 -> data.writeHalfWord(at, bits.toInt())
                4 -> data.writeWord(at, bits.toInt())
                else -> data.writeDoubleWord(at, bits)
            }
        } else {
            for (i in 0 until width) writable((addr + i) / BLOCK_SIZE)[offset(addr + i)] = (bits ushr (8 * i)).toByte()
        }
    }

    fun loadInto(addr: Long, destination: ByteArray, start: Int, length: Int) {
        var done = 0
        while (done < length) {
            val at = offset(addr + done)
            val count = minOf(length - done, BLOCK_SIZE - at)
            val source = span((addr + done) / BLOCK_SIZE)
            val data = source?.data
            if (data == null) destination.fill(source?.fill ?: 0, start + done, start + done + count)
            else data.copyInto(destination, start + done, at, at + count)
            done += count
        }
    }

    fun store(addr: Long, source: ByteArray, start: Int, length: Int) {
        var done = 0
        while (done < length) {
            val at = offset(addr + done)
            val count = minOf(length - done, BLOCK_SIZE - at)
            source.copyInto(writable((addr + done) / BLOCK_SIZE), at, start + done, start + done + count)
            done += count
        }
    }

    fun fill(addr: Long, length: Long, value: Byte) {
        if (length == 0L) return
        val end = addr + length
        var start = addr
        if (offset(start) != 0) {
            val amount = minOf(length, (BLOCK_SIZE - offset(start)).toLong()).toInt()
            partial(start, amount, value)
            start += amount
        }
        val pages = (end - start) / BLOCK_SIZE
        if (pages > 0) {
            replace(start / BLOCK_SIZE, start / BLOCK_SIZE + pages, value)
            start += pages * BLOCK_SIZE
        }
        if (end > start) partial(start, (end - start).toInt(), value)
    }

    private fun partial(addr: Long, count: Int, value: Byte) {
        val page = addr / BLOCK_SIZE
        val current = span(page)
        if (current?.data == null && (current?.fill ?: 0.toByte()) == value) return
        val at = offset(addr)
        writable(page).fill(value, at, at + count)
    }

    /** Traverse source spans in memmove order. Reread the index after each possible split. */
    fun copyTo(target: MemoryInstance, src: Long, dst: Long, count: Long, backward: Boolean) {
        var remaining = count
        while (remaining > 0) {
            val pos = if (backward) src + remaining - 1 else src + count - remaining
            val page = pos / BLOCK_SIZE
            val index = locate(page)
            val next = spans.getOrNull(index)
            val source = next?.takeIf { it.first <= page }
            val chunk = if (backward) {
                val begin = source?.first ?: spans.getOrNull(index - 1)?.end ?: 0
                minOf(remaining, pos + 1 - begin * BLOCK_SIZE)
            } else if (source?.data != null) {
                // A raw tail block can end one byte beyond Long.MAX_VALUE.
                minOf(remaining, (BLOCK_SIZE - offset(pos)).toLong())
            } else {
                val end = source?.end ?: next?.first
                if (end == null) remaining else minOf(remaining, end * BLOCK_SIZE - pos)
            }
            val start = if (backward) remaining - chunk else count - remaining
            val data = source?.data
            if (data == null) target.fill(dst + start, chunk, source?.fill ?: 0)
            else {
                // A right shift may split this source page over two destination pages.
                // Write the tail first before the head can overwrite its source.
                val tail = if (backward) maxOf(0, offset(dst + start) + chunk.toInt() - BLOCK_SIZE) else 0
                val head = chunk.toInt() - tail
                if (tail > 0) target.store(dst + start + head, data, offset(src + start) + head, tail)
                target.store(dst + start, data, offset(src + start), head)
            }
            remaining -= chunk
        }
    }

    /** Canonicalize runs by content so write history cannot change the snapshot. */
    fun snapshot(size: Long): RuntimeMemorySnapshot {
        val runs = mutableListOf<RuntimeMemoryRun>()
        for (span in spans) {
            val data = span.data
            if (data != null && data.any { it != data[0] }) {
                span.frozen = true
                val length = minOf(size - span.first * BLOCK_SIZE, BLOCK_SIZE.toLong()).toInt()
                runs += RuntimeMemoryRun(span.first, 1, 0, RuntimeMemorySnapshot.frozenBlock(data, length))
                continue
            }
            val value = data?.get(0) ?: span.fill
            if (value == 0.toByte()) continue
            val previous = runs.lastOrNull()
            if (previous != null && previous.first + previous.count == span.first && previous.fill == value) {
                runs[runs.lastIndex] = RuntimeMemoryRun(previous.first, span.end - previous.first, value)
            } else runs += RuntimeMemoryRun(span.first, span.end - span.first, value)
        }
        return RuntimeMemorySnapshot.segmented(size, runs)
    }

    fun importBytes(bytes: ByteArray, length: Int) {
        for (i in 0 until length step BLOCK_SIZE) {
            val page = (i / BLOCK_SIZE).toLong()
            if (length - i < BLOCK_SIZE) {
                val tail = ByteArray(BLOCK_SIZE)
                bytes.copyInto(tail, 0, i, length)
                if (tail.any { it != 0.toByte() }) replace(page, page + 1, 0, tail)
                break
            }
            val value = bytes[i]
            var j = i + 1
            while (j < i + BLOCK_SIZE && bytes[j] == value) j++
            if (j < i + BLOCK_SIZE) replace(page, page + 1, 0, bytes.copyOfRange(i, i + BLOCK_SIZE))
            else if (value != 0.toByte()) replace(page, page + 1, value)
        }
    }

    fun restore(runs: List<RuntimeMemoryRun>) {
        for (run in runs) {
            val bytes = run.data?.let { block -> ByteArray(BLOCK_SIZE).also { block.copyInto(it, 0) } }
            spans += Span(run.first, run.first + run.count, run.fill, bytes)
            if (bytes != null) capacity++
        }
    }

    private fun offset(addr: Long): Int = addr.toInt() and (BLOCK_SIZE - 1)
}
