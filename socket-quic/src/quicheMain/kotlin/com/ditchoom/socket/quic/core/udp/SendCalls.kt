@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.udp

import com.ditchoom.socket.quic.SocketRefusal
import com.ditchoom.socket.quic.core.observe.Published
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** How a socket's sends reach the kernel. */
internal sealed interface SendCalls {
    /** As the socket's [CapabilityCell] says: batched where its probe found batching. */
    data object AsProbed : SendCalls

    /**
     * One datagram per call from now on: the kernel refused the batched call itself with [refusal] (a filter that
     * denies `sendmmsg`, a kernel without it) and then took the same datagram sent alone.
     */
    class OneByOne(
        val refusal: SocketRefusal,
    ) : SendCalls
}

/** A socket's [SendCalls]: it starts [SendCalls.AsProbed] and steps down once, for good. Any thread. */
@Published
internal class SendCallsCell {
    private val current = AtomicReference<SendCalls>(SendCalls.AsProbed)

    fun load(): SendCalls = current.load()

    /** The batched call was refused with [refusal] and the datagram taken alone: later sends go one per call. */
    fun refuseBatched(refusal: SocketRefusal) {
        current.compareAndSet(SendCalls.AsProbed, SendCalls.OneByOne(refusal))
    }

    companion object {
        /**
         * What a batched call that took nothing and failed with [refusal] may have refused: the call itself (then the
         * datagram is tried alone, and only its being taken steps the socket down), or only the datagram. A full socket,
         * an oversized datagram or an unreachable network refuse a lone send alike, so they are never tried alone.
         */
        fun refusedBy(refusal: SocketRefusal): RefusedBy =
            when (refusal) {
                SocketRefusal.ENoSys, SocketRefusal.EPerm, SocketRefusal.EInval, SocketRefusal.Unmapped -> RefusedBy.CallOrDatagram
                SocketRefusal.EAgain, SocketRefusal.EMsgSize, SocketRefusal.ENetUnreach, SocketRefusal.EHostUnreach,
                SocketRefusal.EConnRefused, SocketRefusal.ENoBufs, SocketRefusal.EAcces, SocketRefusal.EBadF, SocketRefusal.EIo,
                SocketRefusal.EAddrInUse, SocketRefusal.EAddrNotAvail, SocketRefusal.EAfNoSupport, SocketRefusal.ENoMem,
                SocketRefusal.ENoProtoOpt, SocketRefusal.EPipe, SocketRefusal.EUnpinnable, SocketRefusal.EPinRefused,
                SocketRefusal.EMFile, SocketRefusal.ENFile,
                -> RefusedBy.Datagram
            }
    }
}

/** What a refused batched send may say about the batched call. */
internal enum class RefusedBy { CallOrDatagram, Datagram }
