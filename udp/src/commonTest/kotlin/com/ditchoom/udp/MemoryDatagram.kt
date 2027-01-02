package com.ditchoom.udp

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.LinkFailures
import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.io.datagram.DatagramDelivery
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.ReceiveStep
import com.ditchoom.outcome.End
import com.ditchoom.testkit.udp.CopiedDatagram
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DatagramCapability
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.EcnPreference
import com.ditchoom.transport.datagram.HopLimitPreference
import com.ditchoom.transport.datagram.OnePeerDatagramChannel
import com.ditchoom.transport.datagram.Support
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.channels.Channel

/**
 * An in-memory datagram "network": a routing hub keyed by destination [SocketAddress]. It exists to exercise the datagram trichotomy contract with **no
 * sockets** — the same role `StubUdpChannel` plays for QUIC, and the sans-I/O seam the RFC §6
 * deterministic-simulation story stands on.
 *
 * Datagram semantics are honored faithfully:
 * - **Boundaries preserved** — each send delivers exactly one [Datagram]; nothing is concatenated.
 * - **Per-packet source** — the delivered [Datagram.peer] is the *sender's* local address.
 * - **Copy on send** — the payload is copied into a fresh buffer the receiver owns, so the caller may
 *   keep/pool its buffer (a real socket copies into the kernel).
 * - **Unreliable** — a datagram addressed to an unbound endpoint is silently dropped.
 * - **Capability-honest** — a read-side control-plane field is carried only when [capabilities]
 *   advertises it; otherwise the receiver sees the §7.2 typed absent state.
 * - **Mode is a type** — [bind] returns an [AnyPeerDatagramChannel]; [connectedPair] returns two
 *   [OnePeerDatagramChannel]s whose sends target the fixed peer with no address parameter.
 */
@OptIn(ExperimentalDatagramApi::class)
internal class MemoryDatagramNetwork(
    val capabilities: DatagramCapabilities = FullMemoryCapabilities,
    /** How many datagrams one endpoint's mailbox holds before a send to it is [DatagramSend.Dropped.Full]. */
    private val mailboxLen: Int = Channel.UNLIMITED,
) {
    private val endpoints = HashMap<SocketAddress, Channel<CopiedDatagram>>()

    /** Bind an **addressed** endpoint at [local]; sends addressed to [local] arrive here. */
    fun bind(local: SocketAddress): MemoryAnyPeerDatagramChannel {
        val inbound = Channel<CopiedDatagram>(mailboxLen)
        endpoints[local] = inbound
        return MemoryAnyPeerDatagramChannel(MemoryDatagramCore(local, inbound, this, capabilities))
    }

    /** A **connected** pair: each channel's sends reach the other; peers are fixed by the type. */
    fun connectedPair(
        addrA: SocketAddress,
        addrB: SocketAddress,
    ): Pair<MemoryOnePeerDatagramChannel, MemoryOnePeerDatagramChannel> {
        val inA = Channel<CopiedDatagram>(mailboxLen)
        val inB = Channel<CopiedDatagram>(mailboxLen)
        endpoints[addrA] = inA
        endpoints[addrB] = inB
        val a = MemoryOnePeerDatagramChannel(MemoryDatagramCore(addrA, inA, this, capabilities), peer = addrB)
        val b = MemoryOnePeerDatagramChannel(MemoryDatagramCore(addrB, inB, this, capabilities), peer = addrA)
        return a to b
    }

    fun deliver(
        to: SocketAddress,
        datagram: CopiedDatagram,
    ): DatagramSend {
        // Unreliable: no endpoint bound at `to` → dropped, like a UDP packet into the void. A full mailbox is the one drop the sender is told.
        val mailbox = endpoints[to] ?: return DatagramSend.Sent
        val result = mailbox.trySend(datagram)
        return if (result.isFailure && !result.isClosed) DatagramSend.Dropped.Full else DatagramSend.Sent
    }
}

/**
 * The shared mailbox / capability / close plumbing behind both memory channel modes. The addressing
 * mode itself lives ONLY in the thin wrappers ([MemoryAnyPeerDatagramChannel] /
 * [MemoryOnePeerDatagramChannel]) — the core has no `to ?: connectedPeer` fallback because the
 * destination always arrives already resolved by the wrapper's type.
 */
@OptIn(ExperimentalDatagramApi::class)
internal class MemoryDatagramCore(
    val localAddress: SocketAddress,
    private val inbound: Channel<CopiedDatagram>,
    private val network: MemoryDatagramNetwork,
    val capabilities: DatagramCapabilities,
) {
    private var closed = false
    private var closedAs: End = LinkFailures.weClosed

    val isOpen: Boolean get() = !closed && !inbound.isClosedForReceive

    /** The classic UDP payload ceiling (65535 − 8 UDP − 20 IP). */
    val maxPayload: ByteCount = 65507.bytes

    val delivery: DatagramDelivery = DatagramDelivery.Raw

    private val lender = DatagramLender()

    suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
        val result = inbound.receiveCatching()
        if (!result.isSuccess) return DatagramReceipt.Closed(closedAs)
        val datagram = result.getOrThrow()
        try {
            return lender.lend(datagram.payload, datagram.peer, datagram.ecn, datagram.localAddress, datagram.hopLimit, handler)
        } finally {
            datagram.payload.freeIfNeeded()
        }
    }

    fun sendTo(
        dest: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend {
        if (closed) return DatagramSend.Dropped.Closed
        if (payload.remaining().bytes > maxPayload) return DatagramSend.Dropped.TooBig

        // Copy the payload so the caller keeps ownership of its buffer.
        val slice = payload.slice()
        val bytes = slice.readByteArray(slice.remaining())
        val delivered: PlatformBuffer = BufferFactory.Default.wrap(bytes)

        // Carry each control-plane field only if the capability set advertises both ends of it.
        val ecn =
            if ((capabilities[DatagramCapability.EcnSend] == Support.Present) &&
                (capabilities[DatagramCapability.EcnReceive] == Support.Present) &&
                options.ecn != EcnPreference.OsDefault
            ) {
                // The stamped preference arrives as the read-side verdict — the loopback of a real stack.
                Ecn.fromCodepoint(options.ecn.codepoint)
            } else {
                Ecn.Unknown
            }
        val asked = options.hopLimit
        val hopLimit =
            if ((capabilities[DatagramCapability.HopLimitSend] == Support.Present) &&
                (capabilities[DatagramCapability.HopLimitReceive] == Support.Present) &&
                asked is HopLimitPreference.Hops
            ) {
                HopLimit.of(asked.value)
            } else {
                HopLimit.Unknown
            }
        val localAddr =
            if ((capabilities[DatagramCapability.LocalAddressReceive] == Support.Present)) {
                LocalAddress.of(options.source.fold(osRouting = { localAddress }, from = { it }))
            } else {
                LocalAddress.Unknown
            }

        return network.deliver(
            dest,
            CopiedDatagram(
                payload = delivered,
                peer = localAddress,
                ecn = ecn,
                localAddress = localAddr,
                hopLimit = hopLimit,
            ),
        )
    }

    fun close(how: End = LinkFailures.weClosed) {
        closed = true
        closedAs = how
        inbound.close()
    }
}

/** The addressed memory endpoint: bound by construction, sends REQUIRE `to`. */
@OptIn(ExperimentalDatagramApi::class)
internal class MemoryAnyPeerDatagramChannel(
    private val core: MemoryDatagramCore,
) : AnyPeerDatagramChannel {
    override val localAddress: SocketAddress get() = core.localAddress

    override val isOpen: Boolean get() = core.isOpen

    override val capabilities: DatagramCapabilities get() = core.capabilities

    override val maxPayload: ByteCount get() = core.maxPayload

    override val delivery: DatagramDelivery get() = core.delivery

    override val inARow = InlineRun()

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = core.receiveStep(handler)

    override fun send(
        to: SocketAddress,
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = core.sendTo(to, payload, options)

    override fun close() = core.close()

    /** Test hook: ends the channel as [how], which a receive then answers. */
    fun close(how: End) = core.close(how)
}

/** The connected memory endpoint: one fixed [peer], sends take no address. */
@OptIn(ExperimentalDatagramApi::class)
internal class MemoryOnePeerDatagramChannel(
    private val core: MemoryDatagramCore,
    override val peer: SocketAddress,
) : OnePeerDatagramChannel {
    /** The memory pair knows its local endpoint, so it is a known [LocalAddress]. */
    override val localAddress: LocalAddress = LocalAddress.of(core.localAddress)

    override val isOpen: Boolean get() = core.isOpen

    override val capabilities: DatagramCapabilities get() = core.capabilities

    override val maxPayload: ByteCount get() = core.maxPayload

    override val delivery: DatagramDelivery get() = core.delivery

    override val inARow = InlineRun()

    override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep = core.receiveStep(handler)

    override fun send(
        payload: ReadBuffer,
        options: DatagramSendOptions,
    ): DatagramSend = core.sendTo(peer, payload, options)

    override fun close() = core.close()

    /** Test hook: ends the channel as [how], which a receive then answers. */
    fun close(how: End) = core.close(how)
}

/** A full-capability in-memory endpoint: every control-plane field round-trips through memory. */
@OptIn(ExperimentalDatagramApi::class)
internal val FullMemoryCapabilities =
    DatagramCapabilities {
        present(DatagramCapability.EcnSend)
        present(DatagramCapability.EcnReceive)
        present(DatagramCapability.DscpSend)
        present(DatagramCapability.DontFragment)
        present(DatagramCapability.HopLimitSend)
        present(DatagramCapability.HopLimitReceive)
        present(DatagramCapability.LocalAddressReceive)
        present(DatagramCapability.SourceAddressSelect)
        // Multicast stays absent. SendBuffers stays AnyBuffer even at full control-plane capability: the send here is a copy
        // into a Channel, so a heap buffer is fine. The two are orthogonal axes, not one "how capable is this" dial.
    }
