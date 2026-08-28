package io.ktor.data.files

import kotlinx.io.Buffer
import kotlinx.io.readByteArray

/**
 * Values encoded larger than this are chained across overflow pages instead of stored inline in
 * the leaf cell, so that a single large entity can't force awkward leaf-page splits.
 */
internal const val INLINE_VALUE_LIMIT = 1024

private const val OVERFLOW_HEADER_SIZE = 1 /* type */ + 8 /* next */ + 4 /* payload length */
private const val OVERFLOW_PAYLOAD_CAPACITY = PAGE_SIZE - OVERFLOW_HEADER_SIZE

/**
 * Reads and writes entity payload bytes, transparently chaining overflow pages for values above
 * [INLINE_VALUE_LIMIT]. Stateless aside from the [PageIO] it reads/writes through — allocation is
 * always driven by the caller's per-commit [PageAllocator].
 */
internal class ValueStore(private val io: PageIO) {

    fun write(bytes: ByteArray, allocator: PageAllocator): ValueRef {
        if (bytes.size <= INLINE_VALUE_LIMIT) return ValueRef.Inline(bytes)
        var end = bytes.size
        var next = NO_PAGE
        while (end > 0) {
            val start = maxOf(0, end - OVERFLOW_PAYLOAD_CAPACITY)
            val pageNumber = allocator.allocate()
            val buffer = Buffer()
            buffer.writeByte(PageType.OVERFLOW)
            buffer.writeLong(next)
            buffer.writeInt(end - start)
            buffer.write(bytes, start, end)
            io.writePage(pageNumber, buffer)
            next = pageNumber
            end = start
        }
        return ValueRef.Overflow(next, bytes.size.toLong())
    }

    fun read(ref: ValueRef): ByteArray = when (ref) {
        is ValueRef.Inline -> ref.bytes
        is ValueRef.Overflow -> {
            val out = ByteArray(ref.totalLength.toInt())
            var pageNumber = ref.firstPage
            var offset = 0
            while (pageNumber != NO_PAGE) {
                val buffer = io.readPage(pageNumber)
                val type = buffer.readByte()
                check(type == PageType.OVERFLOW) { "Expected OVERFLOW page, found type $type" }
                val next = buffer.readLong()
                val length = buffer.readInt()
                buffer.readByteArray(length).copyInto(out, offset)
                offset += length
                pageNumber = next
            }
            out
        }
    }

    /** Retires every page in [ref]'s overflow chain (a no-op for inline values) via the caller's [retire] callback. */
    fun free(ref: ValueRef, retire: (Long) -> Unit) {
        if (ref !is ValueRef.Overflow) return
        var pageNumber = ref.firstPage
        while (pageNumber != NO_PAGE) {
            val buffer = io.readPage(pageNumber)
            buffer.readByte()
            val next = buffer.readLong()
            retire(pageNumber)
            pageNumber = next
        }
    }
}
