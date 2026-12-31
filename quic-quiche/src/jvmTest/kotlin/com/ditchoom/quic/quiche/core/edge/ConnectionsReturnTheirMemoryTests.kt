package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.conn.CopySlots
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.demux.ServerConfig
import com.ditchoom.quic.quiche.core.loop.DatagramClass
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.loop.RunningLoop
import com.ditchoom.quic.quiche.core.sched.HandlerChoice
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.TapWindow
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.read
import com.ditchoom.quic.read
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.Cost)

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

    /** A cut-off leaves as many read buffers in the bank as reads met there, one or two: neither is a connection's. */
    @Test
    fun aReadBufferTheBankKeepsForTheNextStreamIsNotARunLeftOut() {
        val before = notGivenBack()
        check(IdleReadBank.process.park(IdleBuffer(BufferPool.io.allocate(IDLE_READ_BYTES.bytes)))) { "the bank is full" }
        assertEquals(before, notGivenBack())
        val held = BufferPool.io.allocate(IDLE_READ_BYTES.bytes)
        assertEquals(before + 1, notGivenBack(), "a run nobody gave back is still seen")
        held.freeNativeMemory()
        assertEquals(before, notGivenBack())
    }

    /**
     * The runs out that a connection or a loop has to give back. The process keeps the unused buffer of a read that ended for the next stream
     * ([IdleReadBank], 256 at most), so the bank is emptied first: how many a cut-off leaves there depends on which reads were open.
     */
    private fun notGivenBack(): Int {
        IdleReadBank.process.drain()
        return PoolRuns.out()
    }

    private fun givesEveryRunBack(
        echo: Boolean,
        abort: Boolean,
        connections: Int = CONNECTIONS,
        echoes: Int = 1,
    ) = recordedBlocking {
        // One connection first: what the process takes once and keeps (a lazily built cache, say) is not a connection's.
        scenario(echo, abort, connections = 1, echoes = 1)
        waitForQuiet()
        val before = notGivenBack()
        TapWindow.open("returned", ConnectionsReturnTheirMemoryTests::class.java).use { taken ->
            scenario(echo, abort, connections, echoes)
            // The loops free what they hold on their own threads as they stop: wait for the count, not for a time.
            var after = notGivenBack()
            var waited = 0
            while (after > before && waited < 200) {
                delay(50.milliseconds)
                after = notGivenBack()
                waited++
            }
            if (after > before) {
                val owners = PoolOwners.snapshot()
                fail(
                    "$connections connections left ${after - before} runs of the I/O pool out (before $before, after $after): " +
                        "${PoolRuns.describe()}\n${owners.describe()}\n${taken.record("still out", owners)}",
                )
            }
        }
    }

    private suspend fun waitForQuiet() {
        var last = notGivenBack()
        repeat(40) {
            delay(50.milliseconds)
            last = notGivenBack().also { now -> if (now == last) return }
        }
    }

    private suspend fun scenario(
        echo: Boolean,
        abort: Boolean,
        connections: Int,
        echoes: Int,
    ) {
        val loops = LoopSet(2, clock = realClock, stack = testNetStack)
        try {
            withCoreServer(
                realClock,
                config = ServerConfig(handlers = HandlerChoice.ConnectionLoop, clocks = realClock.clocks),
                onConnection = { core -> core.public().acceptEachStream { echoBack(this as QuicStream) } },
            ) { server ->
                withTimeout(120.seconds) {
                    repeat(connections) {
                        val c: QuicConnection = connectCore(realClock, server.port, loops = loops).connection.public()
                        if (echo) {
                            val s = c.open().getOrElse { error("$it") }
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
                            if (!abort) s.send.closeWrite()
                        }
                        if (abort) c.abort(QuicAppErrorCode(0)) else c.close().let { }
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
        stream.send.closeWrite()
    }

    private companion object {
        const val CONNECTIONS = 300
        const val IDLE_READ_BYTES = 65_536
    }
}

/**
 * What the I/O pool's classes have out: live slabs' runs less the idle ones, read from the pool itself, less what the
 * process's shared client loops keep as their own: the copy slots they made on use (see [sharedLoopCopyRuns]), which stay
 * until the loop stops and are at most [LoopMemory.COPY_CAP] a loop. [rawOut] is the pool's count with them.
 */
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

    /** The runs out that are not a process loop's own cache. */
    fun out(): Int = outByClass().values.sum()

    /** The pool's own count of runs out, a loop's cache included. */
    fun rawOut(): Int = snapshot().raw.values.sum()

    /** What each of the pool's classes has out, by the class's name, less the shared loops' copy slots in it. */
    fun outByClass(): Map<String, Int> = snapshot().out()

    fun describe(): String {
        val now = snapshot()
        return classes().joinToString { (name, c) -> "$name out=${c.out} slabs=${c.slabs} idle=${c.idle}" } +
            "; the shared loops' copy slots made on use, by class: ${now.cache}"
    }

    /** The pool's count of runs out by class and the shared loops' copy slots in it, read as one value. */
    class Snapshot(
        val raw: Map<String, Int>,
        val cache: Map<String, Int>,
    ) {
        /** What is out, less the loops' own cache. */
        fun out(): Map<String, Int> = raw.mapValues { (name, out) -> out - minOf(out, cache[name] ?: 0) }
    }

    /**
     * The pool's count and the loops' copy slots, one value: neither moved between the two reads. A loop makes a slot's
     * memory (a pool run) and then enters the slot in its table, so a read of the table and then of the pool, or the other
     * way, can be a slot apart, and the gates that subtract the one from the other were a slot or several off while
     * the loops made slots under load. A read is accepted when no loop was making or freeing memory before it, none after,
     * and each loop's count of changes was the same at both ends; otherwise it is read again, until [CONSISTENT_NANOS] pass.
     */
    fun snapshot(): Snapshot {
        val sets = sharedSets()
        return consistently(changes = { loopChanges(sets) }) {
            Snapshot(classes().associate { (name, c) -> name to c.out }, sharedLoopCopyRuns(sets))
        }
    }

    /** Reads [read] until [changes] says nothing was moving before it and the same after it. A read that never settles answers the last. */
    fun <T> consistently(
        changes: () -> List<Any>,
        read: () -> T,
    ): T {
        val bound = System.nanoTime() + CONSISTENT_NANOS
        while (true) {
            val before = changes()
            val value = read()
            val after = changes()
            val settled =
                before == after && before.none { (it is CopySlots.Changes && it.inFlight) || (it is OwnedFactory.Moves && it.inFlight) }
            if (settled || System.nanoTime() > bound) return value
            Thread.onSpinWait()
        }
    }

    /** The shared client loops that are running now: what the process's own memory is counted against. */
    fun startedLoops(): Int = sharedSets().sumOf { runningLoopsOf(it).size }

    /** The shared client loops that are running now, by the datagram class of the set they belong to. */
    fun startedLoopsByClass(): Map<DatagramClass, Int> = sharedSets().associate { it.datagrams to runningLoopsOf(it).size }

    /** The shared loops' identities and copy-slot changes, with the owned factories' moves: equal at both ends of a read when nothing moved. */
    fun changesOfEverything(): List<Any> = loopChanges(sharedSets()) + OwnedFactory.moves()

    /** Every shared loop's identity and its copy slots' changes, in one list: equal at both ends of a read when nothing moved. */
    private fun loopChanges(sets: List<LoopSet>): List<Any> =
        sets.flatMap { set -> runningLoopsOf(set).flatMap { listOf(it, it.shared.slots.changes()) } }

    /**
     * The runs the process's shared client loops hold as copy slots made on use, by the pool class of one slot. A burst of
     * datagrams past a loop's own [LoopMemory.COPY_SLOTS] makes slots, each a pool run, and the loop keeps them for its life
     * (at most [LoopMemory.COPY_CAP] less its own slots a loop): they are not a connection's and no connection ends them.
     * Read alone it can be a slot behind a loop that is making one; [snapshot] reads it with the pool's count.
     */
    fun sharedLoopCopyRuns(sets: List<LoopSet> = sharedSets()): Map<String, Int> {
        val made = HashMap<String, Int>()
        for (set in sets) {
            val slots = runningLoopsOf(set).sumOf { it.shared.slots.madeOnUse() }
            if (slots > 0) made.merge(poolClassOfSlot(set.datagrams), slots, Int::plus)
        }
        return made
    }

    /** The process's shared sets, one a datagram class, asked of the setup lane until every class has one: a set, once made, is kept. */
    @Volatile private var known: List<LoopSet> = emptyList()

    private fun sharedSets(): List<LoopSet> {
        val now = known
        if (now.size >= DatagramClass.entries.size) return now
        return try {
            recordedBlocking { OnSetupLane.run { sharedSets() } }.also { known = it }
        } catch (e: Exception) {
            now
        }
    }

    private fun runningLoopsOf(set: LoopSet): List<RunningLoop> {
        val table =
            LoopSet::class.java
                .getDeclaredField("slots")
                .also { it.isAccessible = true }
                .get(set)
        // On the JVM Kotlin's AtomicArray is the JDK's.
        val array = table as? java.util.concurrent.atomic.AtomicReferenceArray<*> ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            val slot = array.get(i) ?: return@mapNotNull null
            if (slot.javaClass.simpleName != "Running") return@mapNotNull null
            slot.javaClass
                .getDeclaredField("running")
                .also { it.isAccessible = true }
                .get(slot) as RunningLoop
        }
    }

    /** The pool class a slot of this datagram class is a run of: a request is rounded up to 2 KiB, then to the smallest of 4 KiB, 16 KiB. */
    private fun poolClassOfSlot(datagrams: DatagramClass): String =
        when {
            datagrams.bytes <= SMALL2_BYTES -> "small2"
            datagrams.bytes <= SMALL3_BYTES -> "small3"
            else -> "run"
        }

    private const val CONSISTENT_NANOS = 15_000_000_000L
    private const val SMALL2_BYTES = 4 * 1024
    private const val SMALL3_BYTES = 16 * 1024
}
