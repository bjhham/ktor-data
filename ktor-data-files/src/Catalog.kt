package io.ktor.data.files

import kotlinx.io.Buffer
import kotlinx.io.readByteArray

private val MAGIC = "KDBTREE1".encodeToByteArray()
private const val FORMAT_VERSION = 1
private const val MAX_NAME_BYTES = 48

// nameLen(2) + name(MAX_NAME_BYTES) + rootPage(8) + reserved(8)
private const val SLOT_SIZE = 2 + MAX_NAME_BYTES + 8 + 8

// magic(8) + version(4) + pageSize(4) + epoch(8) + freeListHead(8) + nextPageNumber(8) + repoCount(4)
private const val HEADER_SIZE = 8 + 4 + 4 + 8 + 8 + 8 + 4
internal val SLOTS_PER_PAGE = (PAGE_SIZE - HEADER_SIZE) / SLOT_SIZE

internal class RepoEntry(val name: String, var rootPage: Long)

/**
 * The fixed superblock (page 0) that every open [CoWBTreeRepositoryRoot] shares: it maps each
 * named repository to its current tree root page, and tracks the free-list/high-water mark used
 * to allocate new pages. Owned exclusively by the single writer coroutine.
 */
internal class Catalog private constructor(
    var epoch: Long,
    var freeListHead: Long,
    var nextPageNumber: Long,
    val entries: MutableMap<String, RepoEntry>,
) {
    fun setRoot(name: String, rootPage: Long) {
        entries.getOrPut(name) { RepoEntry(name, NO_PAGE) }.rootPage = rootPage
    }

    fun persist(io: PageIO) {
        require(entries.size <= SLOTS_PER_PAGE) {
            "Too many repositories in one file: ${entries.size} > $SLOTS_PER_PAGE"
        }
        val buffer = Buffer()
        buffer.write(MAGIC)
        buffer.writeInt(FORMAT_VERSION)
        buffer.writeInt(PAGE_SIZE)
        buffer.writeLong(epoch)
        buffer.writeLong(freeListHead)
        buffer.writeLong(nextPageNumber)
        buffer.writeInt(entries.size)
        for (entry in entries.values) {
            val nameBytes = entry.name.encodeToByteArray()
            require(nameBytes.size <= MAX_NAME_BYTES) {
                "Repository name '${entry.name}' exceeds $MAX_NAME_BYTES bytes"
            }
            buffer.writeShort(nameBytes.size.toShort())
            buffer.write(nameBytes)
            repeat(MAX_NAME_BYTES - nameBytes.size) { buffer.writeByte(0) }
            buffer.writeLong(entry.rootPage)
            buffer.writeLong(0L) // reserved
        }
        io.writePage(CATALOG_PAGE_NUMBER, buffer)
    }

    companion object {
        fun load(io: PageIO): Catalog {
            val page = io.readPage(CATALOG_PAGE_NUMBER)
            if (page.size < HEADER_SIZE) {
                return Catalog(epoch = 0, freeListHead = NO_PAGE, nextPageNumber = 1, entries = mutableMapOf())
            }
            val magic = page.readByteArray(MAGIC.size)
            require(magic.contentEquals(MAGIC)) { "Not a CoW B+Tree file (bad magic)" }
            val version = page.readInt()
            require(version == FORMAT_VERSION) { "Unsupported CoW B+Tree format version $version" }
            val pageSize = page.readInt()
            require(pageSize == PAGE_SIZE) { "Page size mismatch: file uses $pageSize, this build uses $PAGE_SIZE" }
            val epoch = page.readLong()
            val freeListHead = page.readLong()
            val nextPageNumber = page.readLong()
            val repoCount = page.readInt()
            val entries = LinkedHashMap<String, RepoEntry>()
            repeat(repoCount) {
                val nameLen = page.readShort().toInt()
                val nameBytes = page.readByteArray(MAX_NAME_BYTES)
                val name = nameBytes.decodeToString(0, nameLen)
                val rootPage = page.readLong()
                page.readLong() // reserved
                entries[name] = RepoEntry(name, rootPage)
            }
            return Catalog(epoch, freeListHead, nextPageNumber, entries)
        }
    }
}
