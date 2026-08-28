package io.ktor.data

import kotlinx.atomicfu.AtomicInt
import kotlinx.atomicfu.AtomicLong
import kotlinx.atomicfu.atomic
import kotlin.reflect.KClass

interface RepositoryRoot: AutoCloseable {
    fun <E : Identifiable<ID>, ID : Comparable<ID>> repository(descriptor: RepositoryDescriptor<E, ID>): Repository<E, ID>
}

inline fun <reified E : Identifiable<ID>, reified ID: Comparable<ID>> RepositoryRoot.repository(name: String? = null, idGenerator: IdGenerator<ID>? = null): Repository<E, ID> =
    repository(RepositoryDescriptor(name, E::class, ID::class))

data class RepositoryDescriptor<E : Identifiable<ID>, ID : Comparable<ID>>(
    val name: String?,
    val eClass: KClass<E>,
    val idClass: KClass<ID>,
)

fun interface IdGenerator<out ID : Any> {
    companion object {
        val IntIncrement: IdGenerator<Int> get() {
            val inc: AtomicInt = atomic(0)
            return IdGenerator { inc.incrementAndGet() }
        }
        val UIntIncrement: IdGenerator<UInt> get() {
            var inc = 0u // TODO UInt not in atomicfu yet
            return IdGenerator { ++inc }
        }
        val LongIncrement: IdGenerator<Long> get() {
            val inc: AtomicLong = atomic(0L)
            return IdGenerator { inc.incrementAndGet() }
        }
        val ULongIncrement: IdGenerator<ULong> get() {
            var inc = 0uL // TODO ULong not in atomicfu yet
            return IdGenerator { ++inc }
        }

    }

    fun nextId(): ID
}