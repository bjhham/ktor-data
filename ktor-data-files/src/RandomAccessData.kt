package io.ktor.data.files

import kotlinx.io.Buffer
import kotlinx.io.UnsafeIoApi
import kotlinx.io.files.FileSystem
import kotlinx.io.files.Path
import kotlinx.io.unsafe.UnsafeBufferOperations
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

fun FileSystem.randomAccessSource(path: Path): RandomAccessSource =
    FileChannelData(RandomAccessFile(path.toString(), "r"))

fun FileSystem.randomAccessStorage(path: Path): RandomAccessData =
    FileChannelData(RandomAccessFile(path.toString(), "rw"))

internal class FileChannelData(
    val channel: FileChannel,
    val onClose: () -> Unit
) : RandomAccessData {

    constructor(file: RandomAccessFile): this(file.channel, { file.close() })

    override fun close() {
        channel.close()
        onClose()
    }

    override fun flush() {
        // there is no flush on channel
    }

    override var position: Long
        get() = channel.position()
        set(value) { channel.position(value) }

    @OptIn(UnsafeIoApi::class)
    override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
        if (byteCount == 0L) return 0L
        check(byteCount >= 0L) { "byteCount < 0: $byteCount" }
        var readTotal = 0L
        UnsafeBufferOperations.writeToTail(sink, 1) { data, pos, limit ->
            val maxToCopy = minOf(byteCount.toInt(), limit - pos)
            val buffer = ByteBuffer.wrap(data, pos, maxToCopy)
            readTotal = channel.read(buffer).toLong()
            if (readTotal == -1L) {
                0
            } else {
                readTotal.toInt()
            }
        }
        return readTotal
    }

    @OptIn(UnsafeIoApi::class)
    override fun write(source: Buffer, byteCount: Long) {
        checkOffsetAndCount(source.size, 0, byteCount)
        var remaining = byteCount
        while (remaining > 0) {
            UnsafeBufferOperations.readFromHead(source) { data, pos, limit ->
                val toCopy = minOf(remaining.toInt(), limit - pos)
                val buffer = ByteBuffer.wrap(data, pos, toCopy)
                channel.write(buffer)
                remaining -= toCopy
                toCopy
            }
        }
    }
}

internal fun checkOffsetAndCount(size: Long, offset: Long, byteCount: Long) {
    if (offset !in 0..size || size - offset < byteCount || byteCount < 0) {
        throw IllegalArgumentException(
            "offset ($offset) and byteCount ($byteCount) are not within the range [0..size($size))"
        )
    }
}