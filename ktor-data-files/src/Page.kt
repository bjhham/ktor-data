package io.ktor.data.files

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.io.Buffer

internal const val PAGE_SIZE = 4096
internal const val CATALOG_PAGE_NUMBER = 0L
internal const val NO_PAGE = -1L

internal object PageType {
    const val FREE: Byte = 0
    const val LEAF: Byte = 1
    const val INTERNAL: Byte = 2
    const val OVERFLOW: Byte = 3
}

/**
 * Guards all raw reads/writes against the shared [RandomAccessData] handle, whose `position`
 * field is not safe for concurrent access from multiple coroutines.
 */
internal class PageIO(private val data: RandomAccessData) {
    private val lock = SynchronizedObject()

    fun readPage(pageNumber: Long): Buffer = synchronized(lock) {
        val buffer = Buffer()
        data.position = pageNumber * PAGE_SIZE
        var remaining = PAGE_SIZE.toLong()
        while (remaining > 0) {
            val read = data.readAtMostTo(buffer, remaining)
            if (read <= 0) break
            remaining -= read
        }
        buffer
    }

    fun writePage(pageNumber: Long, buffer: Buffer) = synchronized(lock) {
        data.position = pageNumber * PAGE_SIZE
        data.write(buffer, buffer.size)
    }

    fun flush() = synchronized(lock) {
        data.flush()
    }

    fun close() = synchronized(lock) {
        data.flush()
        data.close()
    }
}

/**
 * Per-commit page allocator. Owned exclusively by the single writer coroutine for the
 * duration of one commit batch, so it needs no internal synchronization of its own.
 */
internal class PageAllocator(
    private val io: PageIO,
    var freeListHead: Long,
    var nextPageNumber: Long,
) {
    fun allocate(): Long {
        val head = freeListHead
        if (head == NO_PAGE) return nextPageNumber++
        val page = io.readPage(head)
        page.readByte() // page type, always FREE
        freeListHead = page.readLong()
        return head
    }

    fun free(pageNumber: Long) {
        val page = Buffer()
        page.writeByte(PageType.FREE)
        page.writeLong(freeListHead)
        io.writePage(pageNumber, page)
        freeListHead = pageNumber
    }
}
