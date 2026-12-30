package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlin.test.Test

private val realClock = RealClock(RealTime.Cost)

/**
 * What a server holds for each idle connection: established, offered, and handled by a [acceptEachStream] that waits for
 * its next stream. The server runs in a JVM of its own ([IdleServerChild]), so every byte read is the server's. Each
 * round adds [CONNECTIONS] connections to a fresh server and reads, per connection:
 * - the Java heap still reachable after full collections;
 * - the native memory the core holds from its buffer factory, read in rounds of its own, as counting keeps a record of
 *   each buffer on the heap;
 * - the resident set's growth, which, the child's heap being fixed and touched from the start, is native memory:
 *   quiche's own and the factory's. It moves in pages and with the JVM's own native memory, so it is the roughest.
 * The rounds of the two kinds alternate, and each number is printed with its spread. Printed, not gated.
 */
class IdleConnectionMemoryTests {
    @Test
    fun whatTheServerHoldsPerIdleConnectionIsReported() =
        recordedBlocking {
            skipOnMissingNativeLib(IdleConnectionMemoryTests::class) {
                val heap = ArrayList<Double>()
                val resident = ArrayList<Double>()
                val factory = ArrayList<Double>()
                repeat(ROUNDS) {
                    round(IdleServer.Counting.Off).let {
                        heap += it.heap
                        resident += it.resident
                    }
                    factory += round(IdleServer.Counting.On).factory
                }
                println("[idle connection memory] server, per idle connection, $ROUNDS rounds of $CONNECTIONS:")
                println("  heap ${spread(heap)}")
                println("  native held from the factory ${spread(factory)}")
                println("  resident growth (native: quiche's and the factory's) ${spread(resident)}")
            }
        }

    /** One round's bytes per connection. */
    private class PerConnection(
        val heap: Double,
        val resident: Double,
        val factory: Double,
    )

    private suspend fun round(counting: IdleServer.Counting): PerConnection =
        IdleServer.start(counting).use { server ->
            val port = server.port()
            val clients = ArrayList<CoreClient>()
            try {
                repeat(WARM) { clients += connectCore(realClock, port, options = IdleServerChild.OPTIONS, loops = realClock.loops) }
                val before = server.measure(WARM)
                repeat(CONNECTIONS) { clients += connectCore(realClock, port, options = IdleServerChild.OPTIONS, loops = realClock.loops) }
                val after = server.measure(WARM + CONNECTIONS)
                PerConnection(
                    heap = (after.heap - before.heap).toDouble() / CONNECTIONS,
                    resident = (after.residentKb - before.residentKb) * KIB / CONNECTIONS,
                    factory = (after.factory - before.factory).toDouble() / CONNECTIONS,
                ).also {
                    if (counting == IdleServer.Counting.Off) {
                        println("[idle connection memory] the heap's growth by class, per connection:")
                        after.classes
                            .map { (type, bytes) -> type to bytes - before.classes.getOrElse(type) { 0L } }
                            .sortedByDescending { it.second }
                            .take(CLASSES_SHOWN)
                            .forEach { (type, bytes) -> println("  %.0f B %s".format(bytes.toDouble() / CONNECTIONS, type)) }
                    }
                    println(
                        "[idle connection memory] round, counting $counting: heap %.0f B, resident %.0f B, factory %.0f B per connection"
                            .format(it.heap, it.resident, it.factory),
                    )
                }
            } finally {
                clients.forEach { it.connection.close(QuicError.NoError) }
            }
        }

    private fun spread(values: List<Double>): String {
        val sorted = values.sorted()
        return "median %.0f B (min %.0f, max %.0f; %s)".format(
            sorted[sorted.size / 2],
            sorted.first(),
            sorted.last(),
            values.joinToString(", ") { "%.0f".format(it) },
        )
    }

    private companion object {
        const val ROUNDS = 3
        const val WARM = 20
        const val CONNECTIONS = 200
        const val KIB = 1_024.0
        const val CLASSES_SHOWN = 25
    }
}
