package io.ktor.data.files

/** A repository's published, immutable-once-read tree state: root page plus the epoch it was committed at. */
internal data class RootSnapshot(val rootPage: Long, val epoch: Long)

private sealed interface PutResult<ID> {
    val oldValue: ValueRef?

    class Updated<ID>(val page: Long, override val oldValue: ValueRef?) : PutResult<ID>
    class Split<ID>(val leftPage: Long, val splitKey: ID, val rightPage: Long, override val oldValue: ValueRef?) : PutResult<ID>
}

/**
 * Pure copy-on-write B+Tree algorithms over pages read/written through [io]. Every write path
 * copies the pages it touches into freshly allocated ones rather than mutating in place; the
 * caller is responsible for publishing the returned root page and retiring superseded ones only
 * once no reader can still be using them (see [ReaderEpochTracker]/[PendingFree]).
 *
 * No rebalancing/merging is performed on delete in v1 — leaves are simply allowed to become
 * sparse or empty.
 */
internal class BTree<ID : Comparable<ID>>(
    private val io: PageIO,
    private val codec: NodeCodec<ID>,
) {
    fun lookup(rootPage: Long, id: ID): ValueRef? {
        if (rootPage == NO_PAGE) return null
        var pageNumber = rootPage
        while (true) {
            val buffer = io.readPage(pageNumber)
            if (buffer.get(0) == PageType.LEAF) {
                val leaf = codec.decodeLeaf(buffer)
                val index = leaf.entries.binarySearchBy(id) { it.key }
                return if (index >= 0) leaf.entries[index].value else null
            }
            val node = codec.decodeInternal(buffer)
            pageNumber = childPageFor(node, id)
        }
    }

    private fun firstLeaf(rootPage: Long): Long {
        var pageNumber = rootPage
        while (pageNumber != NO_PAGE) {
            val buffer = io.readPage(pageNumber)
            if (buffer.get(0) == PageType.LEAF) return pageNumber
            pageNumber = codec.decodeInternal(buffer).leftmostChild
        }
        return NO_PAGE
    }

    /** An ordered full scan of every leaf entry, following the leaf sibling chain. */
    fun scan(rootPage: Long): Sequence<LeafEntry<ID>> = sequence {
        var pageNumber = firstLeaf(rootPage)
        while (pageNumber != NO_PAGE) {
            val leaf = codec.decodeLeaf(io.readPage(pageNumber))
            yieldAll(leaf.entries)
            pageNumber = leaf.nextLeaf
        }
    }

    /** Inserts or overwrites [id]/[value] and returns the new root page plus the value it replaced, if any. */
    fun put(rootPage: Long, id: ID, value: ValueRef, allocator: PageAllocator, retire: (Long) -> Unit): Pair<Long, ValueRef?> {
        if (rootPage == NO_PAGE) {
            val leaf = LeafNode(mutableListOf(codec.leafEntry(id, value)), NO_PAGE)
            val page = allocator.allocate()
            io.writePage(page, codec.encodeLeaf(leaf))
            return page to null
        }
        return when (val result = putRecursive(rootPage, id, value, allocator, retire)) {
            is PutResult.Updated -> result.page to result.oldValue
            is PutResult.Split -> {
                val root = InternalNode(
                    result.leftPage,
                    mutableListOf(InternalEntry(result.splitKey, codec.encodeKey(result.splitKey), result.rightPage)),
                )
                val page = allocator.allocate()
                io.writePage(page, codec.encodeInternal(root))
                page to result.oldValue
            }
        }
    }

    private fun putRecursive(
        pageNumber: Long,
        id: ID,
        value: ValueRef,
        allocator: PageAllocator,
        retire: (Long) -> Unit,
    ): PutResult<ID> {
        val buffer = io.readPage(pageNumber)
        if (buffer.get(0) == PageType.LEAF) {
            val leaf = codec.decodeLeaf(buffer)
            val index = leaf.entries.binarySearchBy(id) { it.key }
            val oldValue = if (index >= 0) leaf.entries[index].value else null
            if (index >= 0) leaf.entries[index].value = value
            else leaf.entries.add(-(index + 1), codec.leafEntry(id, value))
            retire(pageNumber)
            return writeLeafOrSplit(leaf, allocator, oldValue)
        }

        val node = codec.decodeInternal(buffer)
        val childIndex = childIndexFor(node, id)
        val childPage = if (childIndex == 0) node.leftmostChild else node.entries[childIndex - 1].childPage
        val childResult = putRecursive(childPage, id, value, allocator, retire)
        when (childResult) {
            is PutResult.Updated -> {
                if (childIndex == 0) node.leftmostChild = childResult.page
                else node.entries[childIndex - 1].childPage = childResult.page
            }
            is PutResult.Split -> {
                if (childIndex == 0) node.leftmostChild = childResult.leftPage
                else node.entries[childIndex - 1].childPage = childResult.leftPage
                node.entries.add(
                    childIndex,
                    InternalEntry(childResult.splitKey, codec.encodeKey(childResult.splitKey), childResult.rightPage),
                )
            }
        }
        retire(pageNumber)
        return writeInternalOrSplit(node, allocator, childResult.oldValue)
    }

    private fun writeLeafOrSplit(leaf: LeafNode<ID>, allocator: PageAllocator, oldValue: ValueRef?): PutResult<ID> {
        if (codec.projectedLeafSize(leaf.entries) <= PAGE_SIZE) {
            val page = allocator.allocate()
            io.writePage(page, codec.encodeLeaf(leaf))
            return PutResult.Updated(page, oldValue)
        }
        val mid = leaf.entries.size / 2
        val leftEntries = ArrayList(leaf.entries.subList(0, mid))
        val rightEntries = ArrayList(leaf.entries.subList(mid, leaf.entries.size))
        val rightPage = allocator.allocate()
        val leftPage = allocator.allocate()
        io.writePage(rightPage, codec.encodeLeaf(LeafNode(rightEntries, leaf.nextLeaf)))
        io.writePage(leftPage, codec.encodeLeaf(LeafNode(leftEntries, rightPage)))
        return PutResult.Split(leftPage, rightEntries.first().key, rightPage, oldValue)
    }

    private fun writeInternalOrSplit(node: InternalNode<ID>, allocator: PageAllocator, oldValue: ValueRef?): PutResult<ID> {
        if (codec.projectedInternalSize(node.entries) <= PAGE_SIZE) {
            val page = allocator.allocate()
            io.writePage(page, codec.encodeInternal(node))
            return PutResult.Updated(page, oldValue)
        }
        val mid = node.entries.size / 2
        val splitEntry = node.entries[mid]
        val leftEntries = ArrayList(node.entries.subList(0, mid))
        val rightEntries = ArrayList(node.entries.subList(mid + 1, node.entries.size))
        val leftPage = allocator.allocate()
        val rightPage = allocator.allocate()
        io.writePage(leftPage, codec.encodeInternal(InternalNode(node.leftmostChild, leftEntries)))
        io.writePage(rightPage, codec.encodeInternal(InternalNode(splitEntry.childPage, rightEntries)))
        return PutResult.Split(leftPage, splitEntry.key, rightPage, oldValue)
    }

    /** Removes [id] if present and returns the new root page together with the removed value, if any. */
    fun delete(rootPage: Long, id: ID, allocator: PageAllocator, retire: (Long) -> Unit): Pair<Long, ValueRef?> {
        if (rootPage == NO_PAGE) return rootPage to null
        return deleteRecursive(rootPage, id, allocator, retire)
    }

    private fun deleteRecursive(
        pageNumber: Long,
        id: ID,
        allocator: PageAllocator,
        retire: (Long) -> Unit,
    ): Pair<Long, ValueRef?> {
        val buffer = io.readPage(pageNumber)
        if (buffer.get(0) == PageType.LEAF) {
            val leaf = codec.decodeLeaf(buffer)
            val index = leaf.entries.binarySearchBy(id) { it.key }
            if (index < 0) return pageNumber to null
            val removed = leaf.entries.removeAt(index)
            retire(pageNumber)
            val newPage = allocator.allocate()
            io.writePage(newPage, codec.encodeLeaf(leaf))
            return newPage to removed.value
        }

        val node = codec.decodeInternal(buffer)
        val childIndex = childIndexFor(node, id)
        val childPage = if (childIndex == 0) node.leftmostChild else node.entries[childIndex - 1].childPage
        val (newChildPage, removedValue) = deleteRecursive(childPage, id, allocator, retire)
        if (removedValue == null) return pageNumber to null

        if (childIndex == 0) node.leftmostChild = newChildPage else node.entries[childIndex - 1].childPage = newChildPage
        retire(pageNumber)
        val newPage = allocator.allocate()
        io.writePage(newPage, codec.encodeInternal(node))
        return newPage to removedValue
    }

    /** Index `i` such that `id` belongs under `leftmostChild` (i == 0) or `entries[i - 1].childPage`. */
    private fun childIndexFor(node: InternalNode<ID>, id: ID): Int {
        var lo = 0
        var hi = node.entries.size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (node.entries[mid].key <= id) lo = mid + 1 else hi = mid
        }
        return lo
    }

    private fun childPageFor(node: InternalNode<ID>, id: ID): Long {
        val index = childIndexFor(node, id)
        return if (index == 0) node.leftmostChild else node.entries[index - 1].childPage
    }
}
