package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.quic.QuicCloseChoice
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.handleStreams
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A connection gives back every run it took from the process's I/O pool, however it ends. A run taken and not given back
 * pins its whole slab (the pool frees a slab only when every run of it is idle), and the slab is direct memory the process
 * holds until it exits: a server on JDK 21 or older fails with `Cannot reserve .. bytes of direct buffer memory` once
 * enough connections have come and gone (JDK 22+ does not count FFM memory against `MaxDirectMemorySize`, so there it
 * only grows).
 *
 * The measure is the pool's own count of runs out, not the machine's memory, so the test needs neither a collector nor a
 * clock: the runs out before the connections and after the server and the loops that carried them have stopped must be
 * the same.
 */
class ConnectionsReturnTheirMemoryTests {
    @Test
    fun connectionsThatEndNormallyGiveEveryRunBack() = givesEveryRunBack(echo = false, abort = false)

    @Test
    fun connectionsWithAStreamThatEndNormallyGiveEveryRunBack() = givesEveryRunBack(echo = true, abort = false)

    @Test
    fun connectionsCutOffInTheMiddleOfAStreamGiveEveryRunBack() = givesEveryRunBack(echo = true, abort = true)

    /** The caller does what the docs say (the write copies, the buffer stays the caller's, so it frees it): a thousand echoes cost no run. */
    @Test
    fun aThousandEchoesOnOneStreamGiveEveryRunBack() = givesEveryRunBack(echo = true, abort = false, connections = 1, echoes = 1000)

    private fun givesEveryRunBack(
        echo: Boolean,
        abort: Boolean,
        connections: Int = CONNECTIONS,
        echoes: Int = 1,
    ) = recordedBlocking {
        // One connection first: what the process takes once and keeps (a lazily built cache, say) is not a connection's.
        scenario(echo, abort, connections = 1, echoes = 1)
        waitForQuiet()
        val before = PoolRuns.out()
        scenario(echo, abort, connections, echoes)
        // The loops free what they hold on their own threads as they stop: wait for the count, not for a time.
        var after = PoolRuns.out()
        var waited = 0
        while (after > before && waited < 200) {
            delay(50.milliseconds)
            after = PoolRuns.out()
            waited++
        }
        assertTrue(
            after <= before,
            "$connections connections left ${after - before} runs of the I/O pool out (before $before, after $after): ${PoolRuns.describe()}",
        )
    }

    private suspend fun waitForQuiet() {
        var last = PoolRuns.out()
        repeat(40) {
            delay(50.milliseconds)
            last = PoolRuns.out().also { now -> if (now == last) return }
        }
    }

    private suspend fun scenario(
        echo: Boolean,
        abort: Boolean,
        connections: Int,
        echoes: Int,
    ) {
        val loops = LoopSet(2, stack = testNetStack)
        try {
            withCoreServer(
                config = ServerConfig(handlers = HandlerChoice.ConnectionLoop),
                onConnection = { core -> core.public().handleStreams { echoBack(this as QuicStream) } },
            ) { server ->
                withTimeout(120.seconds) {
                    repeat(connections) {
                        val c: QuicConnection = connectCore(server.port, loops = loops).connection.public()
                        if (echo) {
                            val s = c.openStream().getOrElse { error("$it") }
                            repeat(echoes) {
                                val out = BufferPool.io.allocate(64.bytes)
                                repeat(64) { out.writeByte(1) }
                                out.resetForRead()
                                s.send.seam.write(out, policy = Deadline.Within(10.seconds))
                                out.freeNativeMemory()
                                var got = 0
                                while (got < 64) {
                                    s.receive.seam.read(Deadline.Within(10.seconds)) {
                                        got += it.remaining()
                                        it.position(it.limit())
                                    }
                                }
                            }
                            if (!abort) s.send.finish()
                        }
                        c.close(if (abort) QuicCloseChoice.Immediate() else QuicCloseChoice.Graceful())
                    }
                }
            }
        } finally {
            loops.close()
        }
    }

    private suspend fun echoBack(stream: QuicStream) {
        while (true) {
            val more =
                stream.receive.seam
                    .read(Deadline.Within(20.seconds)) { stream.send.seam.write(it, policy = Deadline.Within(20.seconds)) }
                    .fold({ true }, { false })
            if (!more) break
        }
        stream.send.finish()
    }

    private companion object {
        const val CONNECTIONS = 300
    }
}

/** What the I/O pool's classes have out: live slabs' runs less the idle ones, read from the pool itself. */
internal object PoolRuns {
    private class Counts(
        val slabs: Int,
        val idle: Int,
        val runsPerSlab: Int,
    ) {
        val out: Int get() = slabs * runsPerSlab - idle
    }

    private fun counts(
        pool: Any,
        runsPerSlab: Int,
    ): Counts {
        fun call(prefix: String): Int {
            val m = pool.javaClass.declaredMethods.first { it.name.startsWith(prefix) && it.parameterCount == 0 }
            m.isAccessible = true
            return m.invoke(pool) as Int
        }
        return Counts(call("liveSlabCount"), call("idleRunCount"), runsPerSlab)
    }

    private fun classes(): List<Pair<String, Counts>> {
        val io = BufferPool.io

        fun field(name: String): Array<*> =
            io.javaClass
                .getDeclaredField(name)
                .also { it.isAccessible = true }
                .get(io) as Array<*>
        val smalls = field("smalls")
        val larges = field("larges")
        return listOf("run" to counts(io, 16)) +
            smalls.mapIndexed { i, p -> "small$i" to counts(p!!, 16) } +
            larges.mapIndexed { i, p -> "large$i" to counts(p!!, 8) }
    }

    fun out(): Int = classes().sumOf { it.second.out }

    /** What each of the pool's classes has out, by the class's name. */
    fun outByClass(): Map<String, Int> = classes().associate { (name, c) -> name to c.out }

    fun describe(): String = classes().joinToString { (name, c) -> "$name out=${c.out} slabs=${c.slabs} idle=${c.idle}" }
}
