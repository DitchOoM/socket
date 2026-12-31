package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

private val realClock = RealClock(RealTime.Cost)

/** A loop keeps no connection whose dispatcher it ran, once that connection ended. JVM: weak references after a collection. */
class DispatcherLeakTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aConnectionWhoseDispatcherRanIsCollectedOnceItEnded() =
        recordedBlocking {
            withCoreServer(
                realClock,
                config = ServerConfig(handlers = HandlerChoice.ConnectionLoop, clocks = realClock.clocks),
                onConnection = { core -> core.public().acceptEachStream { } },
            ) { server ->
                val seen = List(CONNECTIONS) { used(server.port) }
                val stillReachable = collectedDown(seen)
                assertTrue(stillReachable <= LATEST, "$stillReachable of $CONNECTIONS ended connections are still reachable")
            }
        }

    /** Collects until at most [LATEST] of [seen] are reachable, or the collections ran out; how many still are. */
    private suspend fun collectedDown(seen: List<WeakReference<QuicConnection>>): Int {
        var alive = seen.count { it.get() != null }
        var collections = 0
        while (alive > LATEST && collections++ < COLLECTIONS) {
            System.gc()
            delay(50)
            alive = seen.count { it.get() != null }
        }
        return alive
    }

    private suspend fun used(port: Int): WeakReference<QuicConnection> {
        val connection = connectCore(realClock, port, loops = loops).connection.public()
        withContext(connection.dispatcher) { connection.open().getOrElse { fail("$it") } }
        connection.abort(QuicAppErrorCode(0))
        return WeakReference(connection)
    }

    private companion object {
        const val CONNECTIONS = 20
        const val COLLECTIONS = 100

        /** The last one ended may still be on a stack. */
        const val LATEST = 1
    }
}
