package io.ktor.data.files

import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.KSerializer

internal const val MAX_KEY_BYTES = 256

/**
 * The value half of a leaf cell: either the encoded entity bytes inline, or a pointer to an
 * overflow page chain holding them (see [ValueStore]).
 */
internal sealed interface ValueRef {
    class Inline(val bytes: ByteArray) : ValueRef
    class Overflow(val firstPage: Long, val totalLength: Long) : ValueRef
}

internal class LeafEntry<ID>(val key: ID, val keyBytes: ByteArray, var value: ValueRef)
internal class InternalEntry<ID>(val key: ID, val keyBytes: ByteArray, var childPage: Long)

internal class LeafNode<ID>(val entries: MutableList<LeafEntry<ID>>, var nextLeaf: Long)
internal class InternalNode<ID>(var leftmostChild: Long, val entries: MutableList<InternalEntry<ID>>)

/**
 * Encodes/decodes B+Tree pages by always fully reconstructing a node's entry list rather than
 * maintaining a slotted, in-place-mutable layout — copy-on-write already requires a fresh page
 * on every write, so there is nothing to gain from slot/free-space bookkeeping.
 */
internal class NodeCodec<ID : Comparable<ID>>(
    private val idSerializer: KSerializer<ID>,
    private val format: BinaryFormat,
) {
    fun encodeKey(id: ID): ByteArray {
        val bytes = format.encodeToByteArray(idSerializer, id)
        require(bytes.size <= MAX_KEY_BYTES) { "Encoded key exceeds $MAX_KEY_BYTES bytes" }
        return bytes
    }

    fun decodeKey(bytes: ByteArray): ID = format.decodeFromByteArray(idSerializer, bytes)

    fun leafEntry(id: ID, value: ValueRef): LeafEntry<ID> = LeafEntry(id, encodeKey(id), value)

    fun encodeLeaf(node: LeafNode<ID>): Buffer {
        val buffer = Buffer()
        buffer.writeByte(PageType.LEAF)
        buffer.writeLong(node.nextLeaf)
        buffer.writeInt(node.entries.size)
        for (entry in node.entries) {
            buffer.writeShort(entry.keyBytes.size.toShort())
            buffer.write(entry.keyBytes)
            when (val value = entry.value) {
                is ValueRef.Inline -> {
                    buffer.writeByte(0)
                    buffer.writeInt(value.bytes.size)
                    buffer.write(value.bytes)
                }
                is ValueRef.Overflow -> {
                    buffer.writeByte(1)
                    buffer.writeLong(value.firstPage)
                    buffer.writeLong(value.totalLength)
                }
            }
        }
        check(buffer.size <= PAGE_SIZE) {
            "Leaf node overflowed page size (${buffer.size} > $PAGE_SIZE); caller must split before encoding"
        }
        return buffer
    }

    fun decodeLeaf(buffer: Buffer): LeafNode<ID> {
        val type = buffer.readByte()
        check(type == PageType.LEAF) { "Expected LEAF page, found type $type" }
        val nextLeaf = buffer.readLong()
        val count = buffer.readInt()
        val entries = ArrayList<LeafEntry<ID>>(count)
        repeat(count) {
            val keyBytes = buffer.readByteArray(buffer.readShort().toInt())
            val id = decodeKey(keyBytes)
            val value = if (buffer.readByte() == 0.toByte()) {
                ValueRef.Inline(buffer.readByteArray(buffer.readInt()))
            } else {
                ValueRef.Overflow(buffer.readLong(), buffer.readLong())
            }
            entries += LeafEntry(id, keyBytes, value)
        }
        return LeafNode(entries, nextLeaf)
    }

    fun projectedLeafSize(entries: List<LeafEntry<ID>>): Int {
        var size = 1 + 8 + 4
        for (entry in entries) {
            size += 2 + entry.keyBytes.size + 1
            size += when (val value = entry.value) {
                is ValueRef.Inline -> 4 + value.bytes.size
                is ValueRef.Overflow -> 16
            }
        }
        return size
    }

    fun encodeInternal(node: InternalNode<ID>): Buffer {
        val buffer = Buffer()
        buffer.writeByte(PageType.INTERNAL)
        buffer.writeLong(node.leftmostChild)
        buffer.writeInt(node.entries.size)
        for (entry in node.entries) {
            buffer.writeShort(entry.keyBytes.size.toShort())
            buffer.write(entry.keyBytes)
            buffer.writeLong(entry.childPage)
        }
        check(buffer.size <= PAGE_SIZE) {
            "Internal node overflowed page size (${buffer.size} > $PAGE_SIZE); caller must split before encoding"
        }
        return buffer
    }

    fun decodeInternal(buffer: Buffer): InternalNode<ID> {
        val type = buffer.readByte()
        check(type == PageType.INTERNAL) { "Expected INTERNAL page, found type $type" }
        val leftmostChild = buffer.readLong()
        val count = buffer.readInt()
        val entries = ArrayList<InternalEntry<ID>>(count)
        repeat(count) {
            val keyBytes = buffer.readByteArray(buffer.readShort().toInt())
            val id = decodeKey(keyBytes)
            entries += InternalEntry(id, keyBytes, buffer.readLong())
        }
        return InternalNode(leftmostChild, entries)
    }

    fun projectedInternalSize(entries: List<InternalEntry<ID>>): Int {
        var size = 1 + 8 + 4
        for (entry in entries) size += 2 + entry.keyBytes.size + 8
        return size
    }
}
