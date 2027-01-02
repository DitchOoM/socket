@file:OptIn(ExperimentalDatagramApi::class, DelicateCoroutinesApi::class)

package com.ditchoom.udp.sim

import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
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
import com.ditchoom.outcome.Outcome
import com.ditchoom.testkit.fault.ByteEdit
import com.ditchoom.testkit.fault.FaultSchedule
import com.ditchoom.testkit.fault.ImpairmentEngine
import com.ditchoom.testkit.fault.UnitDecision
import com.ditchoom.testkit.udp.CopiedDatagram
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.lendAndFree
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.DatagramCapabilities
import com.ditchoom.transport.datagram.DatagramCapability
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.HopLimitPreference
import com.ditchoom.udp.MulticastDatagramChannel
import com.ditchoom.udp.MulticastInterface
import com.ditchoom.udp.MulticastLoopback
import com.ditchoom.udp.MulticastMembership
import com.ditchoom.udp.MulticastOperation
import com.ditchoom.udp.MulticastRefused
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * A deterministic, **socket-free** multicast bus — the Tier-A semantic oracle for
 * [MulticastDatagramChannel] (RFC_UNIFIED_NETWORK_TEST_HARNESS.md §2), and the multicast analogue of the
 * unicast [ImpairedDatagramPipe]. Several in-memory endpoints share one logical subnet; a datagram [send]t
 * to a group fans out — in FIFO order, as an isolated copy carrying the **sender's** address as its
 * [Datagram.peer] — to exactly the endpoints that [joinGroup]'d that group *on a matching interface*, and
 * to no one else. It reproduces bit-for-bit under `runTest` virtual time, with none of the CI-container
 * multicast-routing flakiness real sockets bring:
 *
 * - **join is required to receive**, **leave stops delivery**, **groups are isolated**.
 * - **loopback** — a sender that itself joined the group receives its own copy iff its loopback is enabled.
 * - **interface scoping** — a send egresses on the sender's [setOutboundInterface] interface and reaches
 *   only members that joined the group on that interface, with [MulticastInterface.Default] acting as a
 *   wildcard on either side (the kernel-default case) — see [reaches].
 * - **fault injection** — each endpoint owns a per-member [ImpairmentEngine] (its own seeded draw
 *   sequence) applied to its *incoming* copies, so a [FaultSchedule] deterministically drops / duplicates /
 *   delays / corrupts what that member receives — the same neutral schedule that drives the Tier-C relay.
 *
 * [setHopLimit] is range-checked (an out-of-range TTL is the same [IllegalArgumentException] the real
 * channels throw) but does not gate delivery here — hop scope is one subnet; its real `setsockopt` effect
 * is covered by the per-platform control-plane suites.
 *
 * The [scope] is the `runTest` scope: the clean fan-out is synchronous, but a [FaultSchedule] that delays
 * or duplicates a copy schedules it on [scope], so `advanceUntilIdle()` lands it. Confine each endpoint's
 * `receive`/`send` to one coroutine, like a real channel.
 *
 * [bufferFactory] is injected (the allocate-and-transfer hook, exactly as the real channels take it): each
 * delivered [Datagram]'s payload is allocated from it and the source bytes are copied buffer→buffer via the
 * SIMD `xorMaskCopy` primitive — no `ByteArray` ever materializes, so the harness exercises the same buffer
 * path a real consumer does. Ownership of a delivered payload transfers to whoever reads the [Datagram], so
 * a consumer must `freeNativeMemory()` it; any payload never read (endpoint closed, delayed copy racing a
 * [close]) is freed by the fabric itself, so a native-memory factory leaks nothing.
 */
@ExperimentalDatagramApi
class MulticastFabric(
    private val bufferFactory: BufferFactory,
    private val scope: CoroutineScope,
) {
    private val endpoints = mutableListOf<Endpoint>()

    /**
     * Open a new endpoint on the bus, identified by [localAddress]. [faults] impairs the datagrams THIS
     * endpoint *receives* (its link), default clean.
     */
    fun open(
        localAddress: SocketAddress,
        faults: FaultSchedule = FaultSchedule.CLEAN,
    ): MulticastDatagramChannel = Endpoint(localAddress, faults).also { endpoints.add(it) }

    /** Close every endpoint; parked `receive` calls then observe [CopiedReceive.Closed]. */
    fun close() = endpoints.forEach { it.close() }

    /** A group joined on a specific interface — the membership identity (interface-scoped). */
    private data class GroupOnInterface(
        val group: String,
        val iface: MulticastInterface,
    )

    private inner class Endpoint(
        override val localAddress: SocketAddress,
        faults: FaultSchedule,
    ) : MulticastDatagramChannel {
        private val joined = mutableSetOf<GroupOnInterface>()
        private var loopback = MulticastLoopback.Delivered
        private var outboundInterface: MulticastInterface = MulticastInterface.Default
        private val engine = ImpairmentEngine(faults)

        // The inbound queue is the ONE source of truth for this endpoint's lifetime: open == still
        // send-able. UNLIMITED so a send never suspends on a slow reader; FIFO is the ordering guarantee.
        private val inbound = Channel<CopiedDatagram>(Channel.UNLIMITED)

        override val isOpen: Boolean get() = !inbound.isClosedForSend
        override val maxPayload: ByteCount = MAX_UDP_PAYLOAD.bytes
        override val delivery: DatagramDelivery = DatagramDelivery.Raw
        override val capabilities: DatagramCapabilities = MULTICAST_CAPS

        private val lender = DatagramLender()

        override val inARow = InlineRun()

        override suspend fun receiveStep(handler: DatagramHandler): ReceiveStep {
            val took = inbound.receiveCatching()
            return if (took.isSuccess) lender.lendAndFree(took.getOrThrow(), handler) else DatagramReceipt.Closed()
        }

        override fun send(
            to: SocketAddress,
            payload: ReadBuffer,
            options: DatagramSendOptions,
        ): DatagramSend {
            if (!isOpen) return DatagramSend.Dropped.Closed
            // A multicast channel is addressed by type: [to] is the group, required at compile time —
            // the old "no destination" runtime caller error is now unrepresentable.
            val egress = outboundInterface
            for (member in endpoints) {
                if (!member.isOpen) continue // a closed endpoint has no live receive link
                if (!member.receives(to.ip.toString(), egress)) continue // not joined on a matching interface
                if (member === this && loopback == MulticastLoopback.Suppressed) continue // sender's own copy, loopback disabled
                when (val decision = member.engine.decide()) {
                    UnitDecision.Dropped -> {} // this member's link dropped it
                    is UnitDecision.Delivered ->
                        // Each copy is delivered by the receiving member, which allocates it from ITS injected
                        // factory and applies this copy's edits — buffer-native, no ByteArray.
                        decision.copies.forEach { copy ->
                            member.deliver(payload, copy.edits, sender = localAddress, after = copy.afterDelay)
                        }
                }
            }
            return DatagramSend.Sent
        }

        /** True iff this endpoint has joined [groupHost] on an interface that a send out [egress] reaches. */
        private fun receives(
            groupHost: String,
            egress: MulticastInterface,
        ): Boolean = joined.any { it.group == groupHost && it.iface.reaches(egress) }

        /**
         * Allocate an isolated copy of [source]'s remaining bytes from THIS member's injected factory via the
         * SIMD `xorMaskCopy` primitive (no ByteArray), apply this copy's [edits], and deliver it as a
         * [Datagram] whose [Datagram.peer] is the [sender]. [source] is not consumed (a fresh `slice()` view
         * is read). A positive [after] holds the copy on [scope] (a delayed/duplicated fault).
         */
        fun deliver(
            source: ReadBuffer,
            edits: List<ByteEdit>,
            sender: SocketAddress,
            after: Duration,
        ) {
            val src = source.slice()
            val len = src.remaining()
            val payload = bufferFactory.allocate(len.bytes)
            // Buffer→buffer copy through the SIMD xorMaskCopy primitive (mask 0 = verbatim) — no ByteArray
            // ever materializes, so the harness drives the same buffer path a real consumer does.
            payload.xorMaskCopy(src, mask = 0)
            // Each ByteEdit is a single-byte deterministic corruption: flip flipMask's bits of the byte at
            // offset via a positioned buffer read-modify-write (an offset past the copy is a no-op, matching
            // Fault.Corrupt's "short units pass through" contract). Positioned set stays buffer-native.
            for (edit in edits) {
                if (edit.offset in 0 until len) {
                    payload.set(edit.offset, (payload.get(edit.offset).toInt() xor edit.flipMask).toByte())
                }
            }
            payload.resetForRead()
            val datagram =
                CopiedDatagram(
                    payload = payload,
                    peer = sender,
                    ecn = Ecn.Unknown,
                    localAddress = LocalAddress.Unknown,
                    hopLimit = HopLimit.Unknown,
                )
            if (after > Duration.ZERO) {
                scope.launch {
                    delay(after)
                    enqueue(datagram)
                }
            } else {
                enqueue(datagram) // clean path stays synchronous → strictly FIFO
            }
        }

        /**
         * Hand [datagram] to this endpoint's consumer. If the endpoint has already been closed the consumer
         * will never read it — [Channel.trySend] then fails, so the payload (allocated from the injected
         * factory) is freed here rather than leaked. This mirrors the real channels' free-on-non-delivery.
         */
        private fun enqueue(datagram: CopiedDatagram) {
            if (inbound.trySend(datagram).isFailure) datagram.payload.freeNativeMemory()
        }

        override suspend fun joinGroup(membership: MulticastMembership): Outcome<Unit, MulticastRefused> {
            if (!isOpen) {
                return Outcome.failed(MulticastRefused.ChannelClosed(MulticastOperation.JoinGroup))
            }
            val key = GroupOnInterface(membership.group.ip.toString(), membership.networkInterface)
            return if (joined.add(key)) Outcome.Ok else Outcome.failed(MulticastRefused.Membership.AlreadyJoined(membership))
        }

        override suspend fun leaveGroup(membership: MulticastMembership): Outcome<Unit, MulticastRefused> {
            val key = GroupOnInterface(membership.group.ip.toString(), membership.networkInterface)
            return if (joined.remove(key)) Outcome.Ok else Outcome.failed(MulticastRefused.Membership.NotJoined(membership))
        }

        override suspend fun setHopLimit(hops: HopLimitPreference.Hops): Outcome<Unit, MulticastRefused> = Outcome.Ok

        override suspend fun setLoopback(loopback: MulticastLoopback): Outcome<Unit, MulticastRefused> {
            this.loopback = loopback
            return Outcome.Ok
        }

        override suspend fun setOutboundInterface(networkInterface: MulticastInterface): Outcome<Unit, MulticastRefused> {
            outboundInterface = networkInterface
            return Outcome.Ok
        }

        override fun close() {
            if (!inbound.close()) return // idempotent: already closed
            // A closed channel still yields its buffered elements; reclaim every delivered-but-unread payload
            // (ownership never reached a consumer) so a native-memory factory leaks nothing.
            generateSequence { inbound.tryReceive().getOrNull() }
                .forEach { it.payload.freeNativeMemory() }
        }
    }

    companion object {
        const val MAX_UDP_PAYLOAD = 65507

        /**
         * Interface match with [MulticastInterface.Default] as a wildcard on *either* side: two concrete
         * interfaces reach each other only when equal, but a Default egress reaches every member and a
         * Default membership is reached by every egress — the kernel-default routing case.
         */
        private fun MulticastInterface.reaches(other: MulticastInterface): Boolean =
            this == other || this == MulticastInterface.Default || other == MulticastInterface.Default

        private val MULTICAST_CAPS =
            DatagramCapabilities { present(DatagramCapability.Multicast) }
    }
}
