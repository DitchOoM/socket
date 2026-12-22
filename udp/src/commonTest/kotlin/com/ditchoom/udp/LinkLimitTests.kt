@file:OptIn(InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import kotlin.test.Test
import kotlin.test.assertEquals

/** How often the host's interface table is read, and what for. */
class LinkLimitTests {
    private val a = PeerKey.v4(4000, 0x0A000001L)
    private val b = PeerKey.v4(4001, 0x0A000002L)
    private val mtus = mutableMapOf(a to 1500)
    private var reads = 0
    private val shared =
        InterfaceLimits {
            reads++
            InterfaceMtus().apply { mtus.forEach { (address, mtu) -> put(address, mtu) } }
        }

    @Test
    fun linksShareOneReadAndALinkNobodyAsksReadsNothing() {
        val links = List(500) { LinkLimit(shared) }
        assertEquals(0, reads)
        links.forEach { assertEquals(PayloadLimit.of(1472), it.of(a)) }
        assertEquals(1, reads)
    }

    @Test
    fun aWildcardHasNoInterfaceToAskFor() {
        assertEquals(PayloadLimit.Unknown, LinkLimit(shared).of(PeerKey.v4(4000, 0L)))
        assertEquals(PayloadLimit.Unknown, LinkLimit(shared).of(PeerKey.Unknown))
        assertEquals(0, reads)
    }

    @Test
    fun anAddressThatIsNotInTheTableIsLookedForOnceMore() {
        LinkLimit(shared).of(a)
        mtus[b] = 1280
        assertEquals(PayloadLimit.of(1252), LinkLimit(shared).of(b))
        assertEquals(2, reads)
        assertEquals(PayloadLimit.Unknown, LinkLimit(shared).of(PeerKey.v4(1, 0x0A000009L)))
        assertEquals(3, reads)
    }

    @Test
    fun aBurstOfReopenedLinksReadsOnce() {
        val links = List(500) { LinkLimit(shared).also { link -> link.of(a) } }
        mtus[a] = 1300
        links.forEach { it.reopened() }
        assertEquals(1, reads, "nobody asked yet")
        links.forEach { assertEquals(PayloadLimit.of(1272), it.of(a)) }
        assertEquals(2, reads)
    }

    @Test
    fun aChangedNetworkIsReadAgainByTheNextLinkAndALinkThatKnowsKeepsWhatItKnows() {
        val old = LinkLimit(shared)
        old.of(a)
        mtus[a] = 1300
        shared.changed()
        assertEquals(PayloadLimit.of(1472), old.of(a))
        assertEquals(PayloadLimit.of(1272), LinkLimit(shared).of(a))
        assertEquals(2, reads)
    }

    @Test
    fun aRefusalTheKnownLimitExplainsReadsNothingAndOneItDoesNotReadsAgain() {
        val link = LinkLimit(shared)
        assertEquals(PayloadLimit.of(1472), link.refused(a, 1473))
        assertEquals(1, reads)
        mtus[a] = 1300
        assertEquals(PayloadLimit.of(1272), link.refused(a, 1400))
        assertEquals(PayloadLimit.of(1272), link.of(a))
        assertEquals(PayloadLimit.of(1272), link.refused(a, 1400))
        assertEquals(2, reads)
        mtus[a] = 9000
        assertEquals(PayloadLimit.of(8972), link.refused(a, 1000))
        assertEquals(PayloadLimit.of(1272), link.of(a), "within a path the limit only falls")
    }

    @Test
    fun anAddressOnTwoInterfacesHasTheSmallerLimitAndTheScopeIsNotAsked() {
        val table = InterfaceMtus()
        table.put(PeerKey.v6(0, 1L, 2L), 9000)
        table.put(PeerKey.v6(0, 1L, 2L), 1500)
        table.put(PeerKey.v6(0, 1L, 2L), 4000)
        assertEquals(PayloadLimit.of(1452), table.of(PeerKey.v6(5353, 1L, 2L)))
    }
}
