@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.Dial
import com.ditchoom.buffer.writeText
import com.ditchoom.io.write
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.orThrow
import com.ditchoom.transport.readString
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.lang.management.BufferPoolMXBean
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A closed connection leaves no native memory behind. Native memory a connection takes outside the injected buffer factory (the JDK's
 * direct and mapped buffer pools count it) is only given back when the JDK happens to collect, so it grows with the number of
 * connections until a limit forces a collection. The direct-buffer total is read after each batch of closed connections, with no
 * collection in between, and its growth per connection must be zero.
 */
class ConnectionNativeMemoryTest {
    private val direct = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean::class.java).first { it.name == "direct" }

    @Test
    fun closedConnectionsLeaveNoDirectMemoryBehind() =
        runBlocking {
            val server = TcpListener.bindLoopback(0).orReturn { fail("not bound: $it") }
            val serving =
                launch { server.serve { readString(deadline = 5.seconds).let { text -> write { writeText(text) } }.orThrow() } }
            try {
                val port = server.port.number

                suspend fun connectOnceAndClose() {
                    connectTcp(Dial(LOOPBACK, port)) {
                        write { writeText("ping") }.orThrow()
                        readString(deadline = 5.seconds)
                    }.orReturn { fail("no connection: $it") }
                }
                repeat(WARM_UP) { connectOnceAndClose() }
                val used = mutableListOf<Long>()
                val counts = mutableListOf<Long>()
                repeat(BATCHES) {
                    repeat(PER_BATCH) { connectOnceAndClose() }
                    used += direct.memoryUsed
                    counts += direct.count
                }
                println("direct bytes after each batch of $PER_BATCH closed connections: $used")
                println("direct buffers after each batch: $counts")
                // The median of the growth between batches: a collection inside one batch (which gives memory back) does not hide the others.
                val perConnection = used.zipWithNext { a, b -> (b - a) / PER_BATCH }.sorted()[(BATCHES - 1) / 2]
                println("direct bytes left per closed connection: $perConnection")
                assertEquals(0L, perConnection, "direct bytes left behind per closed connection")
            } finally {
                serving.cancel()
                server.stopAccepting()
            }
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val WARM_UP = 50
        const val BATCHES = 5
        const val PER_BATCH = 100
    }
}
