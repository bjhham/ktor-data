package io.ktor.data.files

import io.ktor.data.*
import io.ktor.data.serialization.CopyAndReplaceIdDecoder
import io.ktor.data.serialization.CopyAndReplacePropertiesDecoder
import io.ktor.data.serialization.toAssignmentsBooleanFunction
import io.ktor.data.serialization.toMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.Channel.Factory.BUFFERED
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import kotlin.coroutines.CoroutineContext
import kotlin.reflect.KClass

/**
 * A [RepositoryRoot] backed by a single copy-on-write B+Tree file. Each named repository is a
 * separate tree sharing the same page file; every mutation is applied by a single writer
 * coroutine, which batches whatever operations are queued at the time into one commit. Readers
 * never block on the writer or on each other: each read pins the currently published root
 * snapshot for its duration so pages it touches can't be reclaimed out from under it.
 *
 * Durability is best-effort for v1: writes are not fsynced, and delete performs no
 * rebalancing/merging (leaves may become sparse or empty).
 */
class CoWBTreeRepositoryRoot(
    data: RandomAccessData,
    private val format: BinaryFormat,
    coroutineContext: CoroutineContext,
) : RepositoryRoot {

    private val io = PageIO(data)
    private val valueStore = ValueStore(io)
    private val readerEpochs = ReaderEpochTracker()
    private val pendingFree = PendingFree()
    private val catalog = Catalog.load(io)
    private val roots = mutableMapOf<String, RootSnapshot>()

    init {
        for (entry in catalog.entries.values) {
            roots[entry.name] = RootSnapshot(entry.rootPage, catalog.epoch)
        }
    }

    private class WriteOp(
        val repoName: String,
        val apply: (rootPage: Long, allocator: PageAllocator, retire: (Long) -> Unit) -> Long,
        val done: CompletableDeferred<Unit>,
    )

    private val ops = Channel<WriteOp>(capacity = BUFFERED)

    private val writer = CoroutineScope(coroutineContext).launch {
        for (first in ops) {
            yield() // give concurrently queued ops a chance to join this commit
            val batch = buildList {
                add(first)
                while (true) add(ops.tryReceive().getOrNull() ?: break)
            }
            commit(batch)
        }
    }

    private fun commit(batch: List<WriteOp>) {
        val newEpoch = catalog.epoch + 1
        val allocator = PageAllocator(io, catalog.freeListHead, catalog.nextPageNumber)
        val retire: (Long) -> Unit = { page -> pendingFree.retire(page, newEpoch) }
        val workingRoots = mutableMapOf<String, Long>()
        for (op in batch) {
            val currentRoot = workingRoots.getOrPut(op.repoName) { roots[op.repoName]?.rootPage ?: NO_PAGE }
            val newRoot = op.apply(currentRoot, allocator, retire)
            workingRoots[op.repoName] = newRoot
            catalog.setRoot(op.repoName, newRoot)
        }
        catalog.freeListHead = allocator.freeListHead
        catalog.nextPageNumber = allocator.nextPageNumber
        catalog.epoch = newEpoch
        pendingFree.sweep(readerEpochs.minActiveEpoch(newEpoch) + 1, allocator)
        catalog.freeListHead = allocator.freeListHead
        catalog.persist(io)
        io.flush()
        for (entry in catalog.entries.values) {
            roots[entry.name] = RootSnapshot(entry.rootPage, newEpoch)
        }
        for (op in batch) op.done.complete(Unit)
    }

    /** Queues [block] to run against [repoName]'s current root inside the next writer commit, and suspends until it lands. */
    private suspend fun <T> write(
        repoName: String,
        block: (rootPage: Long, allocator: PageAllocator, retire: (Long) -> Unit) -> Pair<Long, T>,
    ): T {
        var result: T? = null
        val done = CompletableDeferred<Unit>()
        ops.send(
            WriteOp(
                repoName = repoName,
                apply = { root, allocator, retire ->
                    val (newRoot, value) = block(root, allocator, retire)
                    result = value
                    newRoot
                },
                done = done,
            ),
        )
        done.await()
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    /** Pins the currently published root of [repoName] for the duration of [block]. */
    private fun <T> read(repoName: String, block: (rootPage: Long) -> T): T {
        val snapshot = roots[repoName] ?: RootSnapshot(NO_PAGE, catalog.epoch)
        return readerEpochs.pin(snapshot.epoch) { block(snapshot.rootPage) }
    }

    override fun close() {
        writer.cancel()
        io.close()
    }

    @OptIn(InternalSerializationApi::class)
    override fun <E : Identifiable<ID>, ID : Comparable<ID>> repository(descriptor: RepositoryDescriptor<E, ID>): Repository<E, ID> {
        return registerRepository(
            descriptor.name ?: descriptor.eClass.simpleName ?: throw IllegalArgumentException("Repository name cannot be inferred from $descriptor"),
            descriptor.eClass.serializer(),
            descriptor.idClass.serializer(),
            descriptor.idClass
        )
    }

    @PublishedApi
    internal fun <E : Identifiable<ID>, ID : Comparable<ID>> registerRepository(
        name: String,
        entitySerializer: KSerializer<E>,
        idSerializer: KSerializer<ID>,
        idClass: KClass<ID>,
    ): Repository<E, ID> {
        val codec = NodeCodec(idSerializer, format)
        val tree = BTree(io, codec)
        @Suppress("UNCHECKED_CAST")
        val ids = when(idClass) {
            Int::class -> IdGenerator.IntIncrement
            UInt::class -> IdGenerator.UIntIncrement
            Long::class -> IdGenerator.LongIncrement
            ULong::class -> IdGenerator.ULongIncrement
            else -> error("Unsupported ID type: $idClass")
        } as IdGenerator<ID>

        return CoWBTreeRepository(name, entitySerializer, tree, ids)
    }

    private inner class CoWBTreeRepository<E : Identifiable<ID>, ID : Comparable<ID>>(
        private val name: String,
        private val serializer: KSerializer<E>,
        private val tree: BTree<ID>,
        private val ids: IdGenerator<ID>,
    ) : Repository<E, ID> {

        private fun encode(e: E): ByteArray = format.encodeToByteArray(serializer, e)
        private fun decode(bytes: ByteArray): E = format.decodeFromByteArray(serializer, bytes)

        private fun withId(e: E, id: ID): E =
            serializer.deserialize(CopyAndReplaceIdDecoder(source = e.toMap(serializer), id = id))

        private fun withReplacements(e: E, values: FieldValues): E =
            serializer.deserialize(CopyAndReplacePropertiesDecoder(source = e.toMap(serializer), replacements = values))

        override suspend fun createAndGet(e: E): E {
            val entity = withId(e, ids.nextId())
            put(entity)
            return entity
        }

        override suspend fun updateAndGet(e: E): E {
            put(e)
            return e
        }

        override suspend fun create(e: E) {
            createAndGet(e)
        }

        override suspend fun createAll(items: Collection<E>) {
            for (item in items) create(item)
        }

        override suspend fun update(e: E) {
            put(e)
        }

        override suspend fun updateAll(items: Collection<E>) {
            for (item in items) update(item)
        }

        override suspend fun delete(id: ID) {
            write(name) { root, allocator, retire ->
                val (newRoot, removed) = tree.delete(root, id, allocator, retire)
                if (removed != null) valueStore.free(removed, retire)
                newRoot to Unit
            }
        }

        override suspend fun get(id: ID): E? = read(name) { root ->
            tree.lookup(root, id)?.let { decode(valueStore.read(it)) }
        }

        override fun find(predicate: Predicate): Selection<E> = CoWSelection(predicate)

        private suspend fun put(e: E) {
            val bytes = encode(e)
            write(name) { root, allocator, retire ->
                val value = valueStore.write(bytes, allocator)
                val (newRoot, oldValue) = tree.put(root, e.id, value, allocator, retire)
                if (oldValue != null) valueStore.free(oldValue, retire)
                newRoot to Unit
            }
        }

        private fun matchingEntries(predicate: Predicate): List<Pair<ID, E>> {
            val matches = predicate.toAssignmentsBooleanFunction()
            return read(name) { root ->
                tree.scan(root)
                    .map { entry -> entry.key to decode(valueStore.read(entry.value)) }
                    .filter { (_, e) -> matches(e.toMap(serializer)) }
                    .toList()
            }
        }

        private inner class CoWSelection(private val predicate: Predicate) : Selection<E> {
            override suspend fun list(): List<E> = matchingEntries(predicate).map { it.second }

            override suspend fun page(limit: UInt?, offset: UInt?): Page<E> {
                val all = matchingEntries(predicate).map { it.second }
                val afterOffset = if (offset != null) all.drop(offset.toInt()) else all
                val items = if (limit != null) afterOffset.take(limit.toInt()) else afterOffset
                return items.asPage(total = all.size.toUInt())
            }

            override suspend fun patchAll(values: FieldValues) {
                for ((_, e) in matchingEntries(predicate)) update(withReplacements(e, values))
            }

            override suspend fun deleteAll() {
                for ((id, _) in matchingEntries(predicate)) delete(id)
            }

            override suspend fun single(): E = matchingEntries(predicate).map { it.second }.single()

            override suspend fun count(): UInt = matchingEntries(predicate).size.toUInt()
        }
    }
}