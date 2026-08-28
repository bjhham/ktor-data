package io.ktor.data.files

import io.ktor.data.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor

@OptIn(ExperimentalSerializationApi::class)
suspend fun RepositoryRoot(path: Path): RepositoryRoot =
    CoWBTreeRepositoryRoot(
        data = SystemFileSystem.randomAccessStorage(path),
        format = Cbor,
        coroutineContext = currentCoroutineContext()
    )