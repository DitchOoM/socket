package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHost
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos

/**
 * One hosted machine on a loop it shares with others: the one door to it from other threads. The loop turns its [DatagramHost] when a link
 * of it has news, a command was posted or the machine's time has come, and at no other time.
 *
 * Any thread may call both functions.
 */
@InternalDatagramLoopApi
@SubclassOptInRequired(InternalDatagramLoopApi::class)
interface DatagramLoop {
    /**
     * Runs [command] on the loop's thread, in the order posted, and turns the host after it. Links are added and removed, groups joined and
     * applications' wishes handed to the machine from here. A command that does not get to run, because the machine ended first, is told so
     * ([LoopCommand.gone]).
     */
    fun post(command: LoopCommand)

    /**
     * Ends the machine: its links are closed on the loop and [LoopEnded] is told [LoopEnd.Closed]. Safe to call twice, and from any thread.
     *
     * Called on the loop's thread, from a [LoopCommand] or from inside the machine's own flush, it takes effect after the turn that follows or is
     * under way: a machine says goodbye in that turn, and what it wrote is handed to the socket. What a full socket did not take by then is
     * dropped with the links. From another thread it may take effect before a command posted just ahead of it was followed by a turn.
     * [DatagramHost.close] is at once: what the machine wrote in the same turn is not sent.
     */
    fun close()
}

/** What [DatagramLoop.post] runs: on the loop's thread, never during a call of the machine. It must not block: every other machine of the loop waits for it. */
@InternalDatagramLoopApi
@OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)
fun interface LoopCommand {
    fun run(
        host: DatagramHost,
        now: Nanos,
    )

    /** The machine ended, as [how] says, before this could run. On the loop's thread, or the poster's where the loop is gone. */
    fun gone(how: LoopEnd) = Unit
}

/** How a hosted machine ended. Closed. */
@InternalDatagramLoopApi
sealed interface LoopEnd {
    /** [DatagramLoop.close], or the loops it was on were closed. */
    data object Closed : LoopEnd

    /** The machine, or a command posted to it, threw: it was cut off and its links closed. The other machines of the loop go on. */
    @Value
    class MachineThrew(
        val cause: End.Threw,
    ) : LoopEnd

    /** The loop's own wait failed, which ends every machine on it. */
    @Value
    class LoopFailed(
        val cause: End.Threw,
    ) : LoopEnd
}

/**
 * Told once, on the loop's thread, after the last call of the machine and with every link closed. A machine that came when the loop was already
 * gone is told on the thread that called [DatagramLoops.host].
 */
@InternalDatagramLoopApi
fun interface LoopEnded {
    fun ended(how: LoopEnd)

    @InternalDatagramLoopApi
    companion object {
        /** Nobody waits for the end. */
        val Untold: LoopEnded = LoopEnded { }
    }
}
