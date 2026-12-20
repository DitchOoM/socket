@file:OptIn(InternalDatagramLoopApi::class, ExperimentalIoApi::class, InternalIoApi::class)

package com.ditchoom.testkit.udp

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramCloseReason
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceiveResult
import com.ditchoom.io.datagram.DatagramReceiver
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.io.datagram.receive
import com.ditchoom.outcome.Value
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.InternalDatagramLoopApi

/**
 * A received datagram copied out of the endpoint's receive memory into a buffer of the caller's own: a snapshot for tests and
 * benchmarks, which hold datagrams across receives to assert on them. Not part of the supported API; production receives with
 * [receive] / [receiveEach] and keeps only what it must ([ReceivedDatagram.copy], [ReceivedDatagram.retain]).
 */
@ExperimentalDatagramApi
class CopiedDatagram(
    val payload: PlatformBuffer,
    val peer: SocketAddress,
    val ecn: Ecn = Ecn.Unknown,
    val localAddress: LocalAddress = LocalAddress.Unknown,
    val hopLimit: HopLimit = HopLimit.Unknown,
)

/** What [receiveCopied] came to. */
@ExperimentalDatagramApi
sealed interface CopiedReceive {
    /** A datagram was received. */
    @Value
    class Received(
        val datagram: CopiedDatagram,
    ) : CopiedReceive

    /** The source is closed. */
    @Value
    class Closed(
        val reason: DatagramCloseReason = DatagramCloseReason.Normal,
    ) : CopiedReceive
}

/** Lends [datagram] to [handler] as a received one, then frees its payload: a test double's queue delivers through this. */
@ExperimentalDatagramApi
fun DatagramLender.lendAndFree(
    datagram: CopiedDatagram,
    handler: DatagramHandler,
): ReceiveStep =
    try {
        lend(datagram.payload, datagram.peer, datagram.ecn, datagram.localAddress, datagram.hopLimit, handler)
    } finally {
        datagram.payload.freeIfNeeded()
    }

/** This receive's datagram lent to [handler] (and freed after), or the end: a test double that decides on copies delivers through this. */
@ExperimentalDatagramApi
fun CopiedReceive.lendTo(
    lender: DatagramLender,
    handler: DatagramHandler,
): ReceiveStep =
    when (this) {
        is CopiedReceive.Received -> lender.lendAndFree(datagram, handler)
        is CopiedReceive.Closed -> DatagramReceiveResult.Closed(reason)
    }

/** One [receive] whose datagram is copied into a buffer from [factory], readable, which the caller owns. For tests and benchmarks. */
@ExperimentalDatagramApi
suspend fun DatagramReceiver.receiveCopied(factory: BufferFactory = BufferFactory.Default): CopiedReceive =
    when (
        val got =
            receive { datagram ->
                CopiedDatagram(datagram.copy(factory), datagram.peer, datagram.ecn, datagram.localAddress, datagram.hopLimit)
            }
    ) {
        is DatagramReceiveResult.Received -> CopiedReceive.Received(got.value)
        is DatagramReceiveResult.Closed -> CopiedReceive.Closed(got.reason)
    }
