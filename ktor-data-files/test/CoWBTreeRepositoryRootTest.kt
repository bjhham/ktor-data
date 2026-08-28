package io.ktor.data.files

import io.ktor.data.*
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.Serializable
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CoWBTreeRepositoryRootTest {

    private val name = Field<String>("name")
    private val path = Path(java.io.File.createTempFile("cow-btree-test", ".db").apply { deleteOnExit() }.absolutePath)

    private suspend fun open(): RepositoryRoot = RepositoryRoot(path)

    @AfterTest
    fun cleanup() {
        SystemFileSystem.delete(path, mustExist = false)
    }

    @Test
    fun `basic CRUD`() = runTest {
        val root = open()
        val examples: Repository<Example, UInt> = root.repository()

        val first = examples.createAndGet(Example(name = "First"))
        val second = examples.createAndGet(Example(name = "Second"))
        assertEquals(setOf(first, second), examples.all().list().toSet())

        val updated = first.copy(name = "Updated")
        examples.update(updated)
        assertEquals(updated, examples.get(first.id))

        examples.delete(second.id)
        assertEquals(listOf(updated), examples.all().list())
        assertNull(examples.get(second.id))

        root.close()
    }

    @Test
    fun querying() = runTest {
        val root = open()
        val examples: Repository<Example, UInt> = root.repository()

        examples.createAll(
            listOf(
                Example(name = "First"),
                Example(name = "Second"),
                Example(name = "Third"),
            ),
        )
        assertEquals("Third", examples.find(name.isEqualTo("Third")).single().name)
        assertEquals(2u, examples.find(name.isOneOf("First", "Second")).count())

        root.close()
    }

    @Test
    fun `persists across reopen`() = runTest {
        val original = open()
        val examples: Repository<Example, UInt> = original.repository()
        val created = examples.createAndGet(Example(name = "Persisted"))
        original.close()

        val reopened = open()
        val reloadedExamples: Repository<Example, UInt> = reopened.repository()
        assertEquals(created, reloadedExamples.get(created.id))

        reopened.close()
    }
}

@Serializable
data class Example(
    override val id: UInt = 0u,
    val name: String,
) : Identifiable<UInt>
