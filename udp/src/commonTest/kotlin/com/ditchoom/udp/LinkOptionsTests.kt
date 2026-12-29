@file:OptIn(InternalIoApi::class, InternalDatagramLoopApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramSlots
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.HostOptions
import com.ditchoom.io.datagram.OutOfRange
import com.ditchoom.io.datagram.RangedValue
import com.ditchoom.transport.NetworkBinding
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What the options of a link, a host and the loops keep, and what they refuse. */
class LinkOptionsTests {
    @Test
    fun eachWithChangesItsOwnChoiceAndKeepsTheOthers() {
        val spec =
            LinkSpec
                .of(
                    LinkBind.Group
                        .of(GroupStack.V4)
                        .withPort(5353)
                        .withSharing(GroupPort.Shared)
                        .withLoop(GroupLoop.Silent),
                    NetworkBinding.DefaultRoute,
                ).withHopLimit(HopLimit.of(255))
                .withFragmentation(Fragmentation.Forbidden)
                .withBatching(UdpBatching.PublicCallsOnly)
        val bind = assertIs<LinkBind.Group>(spec.bind)
        assertEquals(
            listOf<Any>(GroupStack.V4, 5353, GroupPort.Shared, GroupLoop.Silent),
            listOf(bind.stack, bind.port, bind.sharing, bind.loop),
        )
        assertEquals(
            listOf<Any>(HopLimit.of(255), Fragmentation.Forbidden, UdpBatching.PublicCallsOnly, Peering.AnyPeer),
            listOf(spec.hopLimit, spec.fragmentation, spec.batching, spec.peering),
        )
    }

    @Test
    fun aValueOutOfRangeIsRefusedByItsSettingValueAndRange() {
        fun refused(
            what: RangedValue,
            value: Long,
            set: () -> Any,
        ) {
            val refusal = assertFailsWith<OutOfRange> { set() }
            assertEquals(what to value, refusal.what to refusal.value)
            assertTrue(value !in refusal.range)
        }
        refused(RangedValue.Port, 65_536) { LinkBind.Wildcard.of(WildcardStack.Dual).withPort(65_536) }
        refused(RangedValue.Port, -1) { LinkBind.Group.of(GroupStack.V6).withPort(-1) }
        refused(RangedValue.PeerCacheSize, 0) { HostOptions.Default.withCachedPeers(0) }
        refused(RangedValue.SlotCount, 0) { DatagramSlots.of(0, 1500.bytes) }
        refused(RangedValue.SlotBytes, 65_528) { DatagramSlots.of(1, 65_528.bytes) }
        refused(RangedValue.LoopThreads, 0) { LoopsOptions.Default.withThreads(0) }
    }
}
