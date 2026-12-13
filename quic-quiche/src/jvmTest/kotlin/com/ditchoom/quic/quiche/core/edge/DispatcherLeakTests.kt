package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicCloseChoice
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/** A loop keeps no connection whose dispatcher it ran, once that connection ended. JVM: weak references after a collection. */
class DispatcherLeakTests {
    private val loops = LoopSet(1, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aConnectionWhoseDispatcherRanIsCollectedOnceItEnded() =
        recordedBlocking {
            withCoreServer(
                config = ServerConfig(handlers = HandlerChoice.ConnectionLoop),
                onConnection = { core -> core.public().handleStreams { } },
            ) { server ->
                val seen = List(CONNECTIONS) { used(server.port) }
                val alive = { seen.count { it.get() != null } }
                for (i in 0 until COLLECTIONS) {
                    if (alive() <= LATEST) break
                    System.gc()
                    delay(50)
                }
                assertTrue(alive() <= LATEST, "${alive()} of $CONNECTIONS ended connections are still reachable")
            }
        }

    private suspend fun used(port: Int): WeakReference<QuicConnection> {
        val connection = connectCore(port, loops = loops).connection.public()
        withContext(connection.dispatcher) { connection.openStream().getOrElse { fail("$it") } }
        connection.close(QuicCloseChoice.Immediate())
        return WeakReference(connection)
    }

    private companion object {
        const val CONNECTIONS = 20
        const val COLLECTIONS = 100

        /** The last one ended may still be on a stack. */
        const val LATEST = 1
    }
}
