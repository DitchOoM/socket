package com.ditchoom.tcp.internal.seat

import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** How the peer's side of one connection stands: no end yet ([NotYet]), or the one end every read answers from then on ([Known]). */
internal sealed interface StreamEnd {
    sealed interface NotYet : StreamEnd {
        /** No write call is in the operating system. */
        data object Quiet : NotYet

        /** A write call is in the operating system, and may be told how the connection ended. */
        data object WriteInCall : NotYet

        /** A read met the end of the bytes while a write call was in the operating system: how that call returns says which end it is. */
        data object AsksTheWrite : NotYet
    }

    /** Set once. */
    sealed interface Known : StreamEnd {
        /** The peer finished sending (its FIN). */
        data object PeerFinished : Known

        /** The connection was reset or lost, as [cause] says. */
        class Lost(
            val cause: TransportException,
        ) : Known
    }
}

/**
 * The one truth about how a connection's incoming bytes ended, told by the first call that learns it, a read or a write.
 *
 * A socket reports its error once. Linux hands a reset to whichever call comes first (`sock_error` clears `sk_err`), and a read after
 * that call finds an end of the bytes that looks exactly like the peer's FIN. So a write that is told of a loss notes it here, and a
 * read that meets the end of the bytes asks here which end it is. A write call that is in the operating system at that moment may be
 * the one that took the error: the read then waits for it to return ([StreamEnd.NotYet.AsksTheWrite]), and [decided] is told. A
 * seat's write never blocks, so that wait is as long as one system call.
 *
 * The bytes that came before the end are read first: nothing here is asked before a read meets the end of them.
 *
 * One reader and one writer at a time, on any threads. Two compare-and-sets a write call; nothing is allocated before a loss.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class StreamEnds(
    /** Told once, on the writer's thread, how the stream ended, when a read asked while a write call was in the operating system. */
    private val decided: (StreamEnd.Known) -> Unit = {},
) {
    private val end = AtomicReference<StreamEnd>(StreamEnd.NotYet.Quiet)

    /** The writer: a write call goes into the operating system now. [writeReturned] or [writeFailed] follows. */
    fun writeBegins() {
        // An end that is known stays, whatever the call returns.
        end.compareAndSet(StreamEnd.NotYet.Quiet, StreamEnd.NotYet.WriteInCall).let { }
    }

    /** The writer: the call took bytes, or none now. It was told of no loss, so an end that a read met meanwhile is the peer's. */
    fun writeReturned() {
        if (!end.compareAndSet(StreamEnd.NotYet.WriteInCall, StreamEnd.NotYet.Quiet)) settleAsked(StreamEnd.Known.PeerFinished)
    }

    /**
     * The writer: the call failed with [failure]. A broken pipe says only that no more can be written: the peer may have finished
     * first, and then its reset answered our bytes. Our own close says nothing about the peer. Any other failure is how the
     * connection ended, and no read hears it from the socket again.
     */
    fun writeFailed(failure: TransportException) {
        when (failure.failure) {
            is TransportFailure.Closed.BrokenPipe, is ClosedFault -> writeReturned()
            else -> {
                val lost = StreamEnd.Known.Lost(failure)
                if (!end.compareAndSet(StreamEnd.NotYet.WriteInCall, lost)) settleAsked(lost)
            }
        }
    }

    private fun settleAsked(known: StreamEnd.Known) {
        if (end.compareAndSet(StreamEnd.NotYet.AsksTheWrite, known)) decided(known)
    }

    /** The reader: the bytes are over. Which end it is, or [StreamEnd.NotYet.AsksTheWrite]: [decided] is told then. */
    fun readMetTheEnd(): StreamEnd {
        while (true) {
            when (val now = end.load()) {
                is StreamEnd.Known, StreamEnd.NotYet.AsksTheWrite -> return now
                StreamEnd.NotYet.Quiet ->
                    if (end.compareAndSet(now, StreamEnd.Known.PeerFinished)) return StreamEnd.Known.PeerFinished
                StreamEnd.NotYet.WriteInCall ->
                    if (end.compareAndSet(now, StreamEnd.NotYet.AsksTheWrite)) return StreamEnd.NotYet.AsksTheWrite
            }
        }
    }

    /** The reader, after [StreamEnd.NotYet.AsksTheWrite]: the platform says the connection still stands, so the end is the peer's FIN. */
    fun thePeerFinished(): StreamEnd.Known {
        end.compareAndSet(StreamEnd.NotYet.AsksTheWrite, StreamEnd.Known.PeerFinished).let { }
        // The write may have decided first: what it said stands.
        return end.load() as StreamEnd.Known
    }
}
