package com.ditchoom.trace

import com.ditchoom.outcome.Value

/**
 * An event loop that started while evidence was kept, listed so that a failure reads it while it still runs: a loop a
 * test owns and closes after the failure was captured would otherwise leave no file.
 */
@InternalTraceApi
@Value
class StartedLoop(
    val name: String,
    val loop: LiveLoop,
) : KeptRecord

/** A running loop, as a failure reads it from a thread of its own. */
@InternalTraceApi
fun interface LiveLoop {
    /** Any thread: asks for the loop's counts and recording; the loop's own thread answers on its next pass. */
    fun ask(): LoopAnswer
}

/** A loop's answer to [LiveLoop.ask], read as it stands. */
@InternalTraceApi
fun interface LoopAnswer {
    /** Any thread: the answer so far. */
    fun read(): LoopRead
}

/** What asking a running loop came to. */
@InternalTraceApi
sealed interface LoopRead {
    /** The loop's thread has not answered yet. */
    data object Waiting : LoopRead

    /** The loop's thread wrote what it had counted, [tally], and its recording, [events]. */
    @Value
    class Answered(
        val tally: LoopTally,
        val events: List<TraceEvent>,
    ) : LoopRead

    /**
     * The loop stopped before it answered: [tally] and [events] are what it counted and recorded up to its stop, read
     * once nothing writes them. Its [EndedLoop], kept when it stopped while evidence was still kept, names its end.
     */
    @Value
    class Stopped(
        val tally: LoopTally,
        val events: List<TraceEvent>,
    ) : LoopRead
}

/** A UDP socket a connection or a listener opened while evidence was kept; a failure reads its buffers and drops. */
@InternalTraceApi
@Value
class OpenedSocket(
    /** Which side opened it and the port it is bound to, as a failure names it. */
    val label: String,
    val socket: WatchedSocket,
) : KeptRecord

/** An open socket, read when a test fails. */
@InternalTraceApi
fun interface WatchedSocket {
    /** Any thread: the socket's buffers and what the kernel dropped for it so far. Reads small kernel files. */
    fun read(): SocketRead
}

/** What a failure read of a socket. */
@InternalTraceApi
@Value
class SocketRead(
    val buffers: BuffersRead,
    val drops: SocketDropsRead,
)

/** The socket buffer sizes the socket asked for and the ones the operating system granted, in bytes. */
@InternalTraceApi
sealed interface BuffersRead {
    @Value
    class Granted(
        val requestedReceive: Int,
        val grantedReceive: Int,
        val requestedSend: Int,
        val grantedSend: Int,
    ) : BuffersRead

    /** The platform owns the socket and does not say (Network.framework). */
    data object NotReported : BuffersRead
}

/** The datagrams the kernel dropped for this socket alone because its receive buffer was full. */
@InternalTraceApi
sealed interface SocketDropsRead {
    @Value
    class Counted(
        val datagrams: Long,
    ) : SocketDropsRead

    /**
     * This operating system keeps no per-socket count a process can read: Linux does (`/proc/net/udp`'s `drops`, the
     * counter `SO_RXQ_OVFL` reports), macOS does not, so its system-wide `udp` counters are all there is.
     */
    data object NotKept : SocketDropsRead
}
