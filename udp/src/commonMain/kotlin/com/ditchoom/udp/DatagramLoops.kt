@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.datagram.DatagramMachine
import com.ditchoom.io.datagram.DatagramSlots
import com.ditchoom.io.datagram.HostOptions
import com.ditchoom.io.datagram.OutOfRange
import com.ditchoom.io.datagram.RangedValue
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.datagram.close

/**
 * A few threads that any number of datagram machines run on ([EngineFound.Ready.loops]): a server's thousand sessions hold
 * [LoopsOptions.threads] threads and not a thousand. Each machine lives on one of them, the one with the fewest when it came, and is called
 * from no other thread. A thread is started when the first machine is put on it and ends with [close].
 *
 * The machines' links are [engine]'s: open them with it, on a thread that may wait, and add them to the host from a [LoopCommand]. An open can
 * take seconds (Network.framework's waits for the connection), and every machine of the loop would wait with it. A thread's machines share the
 * memory datagrams are received into and written from ([LoopsOptions.slots]), so one that waits holds none; a machine hosted with slots of its
 * own ([HostOptions.withSlots]) has memory of its own.
 *
 * A machine is for a limited number of peers. A host keeps the keys of [HostOptions.cachedPeers], and with more than that at once a datagram of
 * a peer it does not hold makes one, of 40 bytes. A server with any number of peers reads the address bits of its link itself
 * ([com.ditchoom.io.datagram.DatagramInbox]).
 *
 * ```kotlin skip="for the author of an engine"
 * val session = loops.host(machine)
 * when (val opened = loops.engine.open(spec)) {
 *     is Opened.Link ->
 *         session.post(
 *             object : LoopCommand {
 *                 override fun run(host: DatagramHost, now: Nanos) {
 *                     if (host.add(opened.local, opened.link) != LinkAdded.Added) opened.link.close()
 *                 }
 *
 *                 // The machine ended first: the link is still the caller's.
 *                 override fun gone(how: LoopEnd) {
 *                     opened.link.close()
 *                 }
 *             },
 *         )
 *     is Opened.Refused -> session.post { _, _ -> machine.noSocket(opened.refusal) }
 * }
 * ```
 */
@EngineApi
@SubclassOptInRequired(InternalDatagramLoopApi::class)
interface DatagramLoops {
    val engine: DatagramEngine

    /** How many threads run. */
    val running: Int

    /**
     * Puts [machine] on a loop, where it is flushed once at the start; a command posted at once may run before that. [ended] is told once when it is
     * over: at once, with [LoopEnd.Closed], when these loops are closed.
     */
    fun host(
        machine: DatagramMachine,
        options: HostOptions = HostOptions.Default,
        ended: LoopEnded = LoopEnded.Untold,
    ): DatagramLoop

    /** Ends every machine and every thread. Safe to call twice; it does not wait: the threads give the loops' memory back a moment later. */
    fun close()

    /**
     * Ends them as [close] does, also after it, and returns once every thread that ran here has given back what it held: its machines' links, the
     * memory they shared and what it waited with. A pool of the caller's can be closed right after. [how] sets the limit as for a [Datagrams]
     * ([close][com.ditchoom.transport.datagram.close]): its own for [Shutdown.Graceful], the default one of that for [Shutdown.Immediate]. The machines end at once
     * either way. A machine or a command that does not return holds its thread, and then the answer is [ShutdownReport.Incomplete], at the limit. Once a machine was hosted, a close that left nothing says [ShutdownReport.Clean.HandedOver]: what its links sent is not seen here.
     */
    suspend fun close(how: Shutdown): ShutdownReport
}

/** How [DatagramLoops] are made. */
@EngineApi
class LoopsOptions private constructor(
    /** At most this many threads run. */
    val threads: Int,
    /** The memory a thread's machines share. */
    val slots: DatagramSlots,
    /** What the threads are called, each with its number. */
    val name: String,
) {
    /** @throws OutOfRange for a number outside 1 to 1,024. */
    fun withThreads(threads: Int): LoopsOptions {
        if (threads.toLong() !in THREADS) throw OutOfRange(RangedValue.LoopThreads, threads.toLong(), THREADS)
        return LoopsOptions(threads, slots, name)
    }

    fun withSlots(slots: DatagramSlots): LoopsOptions = LoopsOptions(threads, slots, name)

    fun withName(name: String): LoopsOptions = LoopsOptions(threads, slots, name)

    @EngineApi
    companion object {
        private val THREADS = 1L..1_024L

        /** One thread, [DatagramSlots.Standard]. */
        val Default: LoopsOptions = LoopsOptions(1, DatagramSlots.Standard, "datagram-loop")
    }
}
