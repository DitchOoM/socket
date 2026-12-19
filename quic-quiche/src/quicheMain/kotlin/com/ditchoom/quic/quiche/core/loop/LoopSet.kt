@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.io.loop.Published
import com.ditchoom.io.loop.pool.FixedPool
import com.ditchoom.io.loop.pool.MemoryHold
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.core.conn.ClientSession
import com.ditchoom.quic.quiche.core.conn.FlightArena
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.conn.SessionScratch
import com.ditchoom.quic.quiche.core.observe.LoopCounts
import com.ditchoom.quic.quiche.core.observe.LoopEnd
import com.ditchoom.quic.quiche.core.ready.NativePoller
import com.ditchoom.quic.quiche.core.ready.NetStack
import com.ditchoom.quic.quiche.core.ready.PollerOpened
import com.ditchoom.quic.quiche.core.ready.jdkPoller
import com.ditchoom.quic.quiche.core.sched.CallerSend
import com.ditchoom.quic.quiche.core.sched.HandlerPool
import com.ditchoom.quic.quiche.core.sched.HandlerThreads
import com.ditchoom.quic.quiche.core.sched.PoolSlot
import com.ditchoom.quic.quiche.core.sched.SendRule
import com.ditchoom.quic.quiche.core.sched.callerLanesOf
import com.ditchoom.quic.quiche.core.sched.laneCount
import com.ditchoom.quic.quiche.core.sched.sendRuleOfThisRuntime
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.MonotonicClock
import com.ditchoom.quic.quiche.core.time.QuicheTime
import com.ditchoom.quic.quiche.core.time.WaitResolution
import com.ditchoom.quic.quiche.core.udp.BatchLimits
import com.ditchoom.quic.quiche.core.udp.NativeIo
import com.ditchoom.quic.quiche.core.udp.ReceiveBatch
import com.ditchoom.quic.quiche.core.udp.ReceiveBuffer
import com.ditchoom.quic.quiche.core.udp.SendBatch
import com.ditchoom.quic.quiche.core.udp.nativeBytes
import com.ditchoom.quic.quiche.link.NativeLinks
import com.ditchoom.quic.quiche.link.SlabSource
import com.ditchoom.quic.quiche.link.nativeLinks
import com.ditchoom.sansio.PassCounter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

private sealed interface Slot {
    data object Unstarted : Slot

    class Running(
        val running: RunningLoop,
    ) : Slot

    data object Closed : Slot
}

/**
 * [size] client loops, each started on its first connection. A new connection goes where [LoopChoice] says: the densest
 * loop that is not busy, a fresh loop when each started one is; a loop that stopped is replaced by a fresh one. A loop with no connection stays parked in its poller: there are at most
 * [size] of them.
 */
@Published
internal class LoopSet(
    val size: Int,
    private val clock: LoopClock = MonotonicClock,
    /** The flight payload arena each loop's connections share. */
    private val flightArenaBytes: Int = LoopMemory.ARENA_BYTES,
    /** The stack every loop of this set and every socket on them use: the setup lane's, which only the lane makes. */
    val stack: NetStack,
    /** Which threads send on this set's sockets. */
    private val sends: SendRule = sendRuleOfThisRuntime,
    /** The largest datagram each loop's buffers hold: a connection on this set sends and receives no larger. */
    val datagrams: DatagramClass = DatagramClass.Standard,
    /** A handler step that holds a thread of the set's pool, or one of its loops', longer than this is reported, and only reported. */
    private val handlerStallBound: Duration = HandlerPool.DEFAULT_STALL_BOUND,
    /** Starts a loop's thread. */
    private val starter: (Loop, String) -> LoopStart = ::startLoop,
    /** Which loop takes a new connection. */
    private val placing: LoopPlacing = placingOfThisRuntime,
    /** The links a socket on a loop of this set can be opened as: the platform's, which a test wraps to count what its sockets do. */
    private val links: () -> NativeLinks = ::nativeLinks,
) : Loops {
    private val slots = AtomicArray(Array<Slot>(size) { Slot.Unstarted })

    /** The threads that run handlers of this set's connections, started by the first; stopped with the set. */
    val handlers = PoolSlot(HandlerThreads.Own(HandlerPool.CLIENT_THREADS), HANDLER_THREAD_PREFIX, handlerStallBound)

    /** Any thread: the loop for the next connection, counted against it, started if it had not started. */
    fun place(
        factory: BufferFactory,
        api: QuicheApi,
    ): Placement {
        val choice = LoopChoice(placing)
        for (i in 0 until size) {
            when (val slot = slots.loadAt(i)) {
                is Slot.Unstarted -> choice.unstarted(i)
                is Slot.Running -> slot.running.loop.let { choice.running(i, it.connections.value(), it.counts.load.busyPermille()) }
                is Slot.Closed -> return Placement.SetClosed
            }
        }
        val best = choice.chosen()
        return when (val slot = slots.loadAt(best)) {
            is Slot.Closed -> Placement.SetClosed
            is Slot.Unstarted -> start(best, slot, factory, api)
            is Slot.Running ->
                when (
                    slot.running.loop.life
                        .load()
                ) {
                    is LoopLife.Alive -> {
                        slot.running.loop.connections
                            .increment()
                        Placement.Placed(slot.running)
                    }
                    is LoopLife.Stopped -> {
                        slots.compareAndSetAt(best, slot, Slot.Unstarted)
                        place(factory, api)
                    }
                }
        }
    }

    /** Any thread: what each started loop has done so far, for a test or a report to read. */
    fun countsOfStarted(): List<LoopCounts> =
        (0 until size).mapNotNull { i ->
            when (val slot = slots.loadAt(i)) {
                is Slot.Running -> slot.running.loop.counts
                is Slot.Unstarted, is Slot.Closed -> null
            }
        }

    /** Any thread: stops every loop; their connections end, and the set places no more. */
    fun close() {
        stopLoops { Runnable { } }
    }

    /**
     * Any thread: stops every loop as [close] does, and returns the handle that completes once each started loop has stopped,
     * every connection on it, a lingering one too, freed.
     */
    fun stop(): LoopsStopped {
        val stopped = ArrayList<CompletableDeferred<Unit>>(size)
        stopLoops { CompletableDeferred<Unit>().also(stopped::add).let { done -> Runnable { done.complete(Unit) } } }
        return LoopsStopped(stopped)
    }

    private inline fun stopLoops(then: () -> Runnable) {
        for (i in 0 until size) {
            when (val slot = slots.exchangeAt(i, Slot.Closed)) {
                is Slot.Running -> slot.running.loop.close(then())
                is Slot.Unstarted, is Slot.Closed -> Unit
            }
        }
        handlers.stop()
    }

    private fun start(
        index: Int,
        seen: Slot,
        factory: BufferFactory,
        api: QuicheApi,
    ): Placement {
        val memory = LoopAllocation(factory)
        val limits = BatchLimits(maxDatagrams = RECEIVE_BATCH, maxDatagramSize = datagrams.bytes)
        val buffers =
            List(limits.maxDatagrams) {
                ReceiveBuffer(it, memory.need(datagrams.receiveSlotBytes) { return memory.freed(Placement.NotJdkMemory) })
            }
        val sendBytes = memory.need(datagrams.sendBytes) { return memory.freed(Placement.NotJdkMemory) }
        val laneBytes =
            List(sends.laneCount(LOOP_LANES)) { memory.need(datagrams.laneBytes) { return memory.freed(Placement.NotJdkMemory) } }
        val io =
            when (stack) {
                is NetStack.Jdk ->
                    when (val made = jdkViewsOf(stack, buffers)) {
                        is JdkViewsMade.Made -> LoopIo.Jdk(made.views)
                        is JdkViewsMade.NotJdkMemory -> return memory.freed(Placement.NotJdkMemory)
                    }
                is NetStack.Native ->
                    LoopIo.Native(
                        stack.shim,
                        memory.need(NativeIo.RECV_RECORD * NativeIo.MAX_RECEIVE) { return memory.freed(Placement.NotJdkMemory) },
                        List(1 + laneBytes.size) {
                            val count = if (it == 0) datagrams.sendLimits.maxDatagrams else datagrams.laneLimits.maxDatagrams
                            memory.need(NativeIo.SEND_RECORD * count) { return memory.freed(Placement.NotJdkMemory) }
                        },
                        links,
                    )
            }
        val copies = List(LoopMemory.COPY_SLOTS) { memory.need(datagrams.bytes) { return memory.freed(Placement.NotJdkMemory) } }
        val drains = List(LoopMemory.DRAIN_SLOTS) { memory.need(LoopMemory.DRAIN_BYTES) { return memory.freed(Placement.NotJdkMemory) } }
        val arena = memory.need(flightArenaBytes) { return memory.freed(Placement.NotJdkMemory) }
        val sessionBytes =
            List(ClientSession.SCRATCH_SLOTS) { memory.need(ClientSession.TICKET_BYTES) { return memory.freed(Placement.NotJdkMemory) } }
        val poller =
            when (stack) {
                is NetStack.Jdk -> jdkPoller(stack)
                is NetStack.Native ->
                    when (val opened = NativePoller.open(stack.shim, READY_EVENTS)) {
                        is PollerOpened.Opened -> opened.poller
                        is PollerOpened.Refused -> return memory.freed(Placement.PollerRefused(opened.refusal))
                    }
            }
        val out = LoopSend(SendBatch(sendBytes, datagrams.sendLimits), { spareOf(factory, stack, datagrams) })
        val receiveBytes = buffers.map { it.bytes }
        // The receive buffers are the loop's alone, freed when it stops; the rest is shared with its connections.
        val sharedBytes = memory.all().filter { bytes -> bytes !== sendBytes && receiveBytes.none { it === bytes } }
        val slabs = SlabSource(limits, factory)
        val passes = PassCounter()
        val shared = LoopMemory(copies, drains, FlightArena(arena)) { factory.nativeBytes(datagrams.bytes) }.countedBy(passes)
        val hold =
            MemoryHold<LoopEnd>(
                Runnable {
                    shared.close()
                    sharedBytes.forEach { it.free() }
                    slabs.free()
                    out.free()
                },
            )
        val id = LoopIds.next()
        val name = "$THREAD_PREFIX-$id"
        val loop =
            Loop(
                id = id,
                name = name,
                poller = poller,
                clock = clock,
                receive = ReceiveBatch(FixedPool(limits.maxDatagrams) { buffers[it] }, limits),
                freeOnStop =
                    { end ->
                        receiveBytes.forEach { it.free() }
                        hold.founding.release(end)
                    },
                time = QuicheTime.of(api, clock),
                handlerStallBound = handlerStallBound,
                passes = passes,
            )
        val running =
            RunningLoop(
                loop = loop,
                io = io,
                shared = shared,
                hold = hold,
                waits = waitsOf(stack),
                out = out,
                lanes = callerLanesOf(laneBytes.size) { CallerSend(it, SendBatch(laneBytes[it], datagrams.laneLimits, lane = it + 1)) },
                sessions = FixedPool(sessionBytes.size) { SessionScratch(it, sessionBytes[it]) },
                handlers = handlers,
                slabs = slabs,
            )
        val taken = Slot.Running(running)
        if (!slots.compareAndSetAt(index, seen, taken)) {
            loop.close(Runnable { })
            begin(loop, name)
            return place(factory, api)
        }
        loop.connections.increment()
        return when (val started = begin(loop, name)) {
            is LoopStart.Started -> Placement.Placed(running)
            is LoopStart.Refused -> {
                slots.compareAndSetAt(index, taken, Slot.Unstarted)
                Placement.ThreadRefused(started.thrown)
            }
        }
    }

    /** Starts [loop]'s thread; a thread the platform refused never runs the loop, so the loop is stopped here and frees what it holds. */
    private fun begin(
        loop: Loop,
        name: String,
    ): LoopStart = starter(loop, name).also { if (it is LoopStart.Refused) loop.stopHere(LoopEnd.ThreadRefused(it.thrown.throwable)) }

    companion object {
        /** The prefix of every client loop thread's name; the loop's own number follows. */
        const val THREAD_PREFIX = "quic-core-client"

        /** The prefix of every client handler thread's name. */
        const val HANDLER_THREAD_PREFIX = "quic-core-client-handler"
    }
}

/** How finely a loop on [stack] wakes on a timed wait. */
internal fun waitsOf(stack: NetStack): WaitResolution =
    when (stack) {
        is NetStack.Jdk -> stack.waits
        is NetStack.Native -> stack.waits
    }

/** The number of loops the shared set, [Loops.Shared], spreads connections over. */
internal const val DEFAULT_CLIENT_LOOPS = 2

private const val RECEIVE_BATCH = 64

/** The ready sockets one native wait reports: as many as the loop's ready-token array holds. */
private const val READY_EVENTS = 256

/**
 * The largest datagram any core socket receives whole, a 9000-byte jumbo frame's; a larger one is counted as truncated and
 * dropped. A loop's buffers hold its [DatagramClass]'s size, at most this.
 */
internal const val MAX_DATAGRAM = 9000
