package io.ktor.data.files

import kotlinx.io.RawSink
import kotlinx.io.RawSource

interface RandomAccess {
    var position: Long
}

interface RandomAccessSink: RandomAccess, RawSink, AutoCloseable

interface RandomAccessSource: RandomAccess, RawSource, AutoCloseable

interface RandomAccessData: RandomAccessSink, RandomAccessSource, AutoCloseable