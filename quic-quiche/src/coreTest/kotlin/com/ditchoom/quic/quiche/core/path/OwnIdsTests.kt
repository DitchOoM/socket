package com.ditchoom.quic.quiche.core.path

import com.ditchoom.quic.network
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.quic.quiche.OwnIdFacts
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.SystemEntropy
import com.ditchoom.quic.quiche.core.life.QuicheConnRef
import com.ditchoom.quic.quiche.core.observe.testDriverActions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A client's push-out decision on the facts quiche reports ([OwnIdFacts]), scripted: it pushes only with no id of ours
 * spare at the peer, never the carrying path's id, never at quiche's capacity, and never while a probe is open; each probe
 * abandoned unanswered counts one id the peer may hold unseen.
 */
class OwnIdsTests {
    private val quiche = ScriptedIds()
    private val own =
        OwnIds(
            QuicheConnRef(quiche, QuicheConn(1L)),
            IdIssuer(BufferFactory.network(), testDriverActions()),
            SystemEntropy.shared,
            BufferFactory.network(),
        )

    @AfterTest
    fun free() = own.free()

    @Test
    fun aLandingWithNoSpareAtThePeerPushesOneIdOutWithRetireIfNeeded() {
        quiche.facts = facts(spares = 0, lowest = LEFT)
        own.landed()
        assertEquals(listOf(true), quiche.issued, "one id, with retire_if_needed")
        assertEquals(Push.Pushed, own.took())
        assertEquals(Push.None, own.took(), "the outcome is read once")
    }

    @Test
    fun nothingIsPushedWhileThePeerHoldsASpare() {
        quiche.facts = facts(spares = 1, lowest = LEFT)
        own.landed()
        assertEquals(emptyList(), quiche.issued)
        assertEquals(Push.None, own.took())
    }

    @Test
    fun theCarryingPathsIdIsNeverAskedFor() {
        quiche.facts = facts(spares = 0, lowest = CARRYING)
        own.landed()
        assertEquals(emptyList(), quiche.issued)
    }

    @Test
    fun nothingIsPushedWhenQuicheNamesNoLowestId() {
        quiche.facts = facts(spares = 0, lowest = UNKNOWN)
        own.landed()
        assertEquals(emptyList(), quiche.issued)
    }

    /** At quiche's capacity a push would be refused, and an unpatched quiche would raise Retire Prior To anyway. */
    @Test
    fun atQuichesCapacityNothingIsIssuedAndTheMarkSaysSo() {
        quiche.facts = facts(spares = 0, lowest = LEFT, full = true)
        own.landed()
        assertEquals(emptyList(), quiche.issued)
        assertEquals(Push.AtCapacity, own.took())
    }

    @Test
    fun anIdQuicheRefusesIsMarkedRefused() {
        quiche.facts = facts(spares = 0, lowest = LEFT)
        quiche.refuse = true
        own.landed()
        assertEquals(Push.Refused, own.took())
    }

    @Test
    fun aTopUpWhileAProbeIsOpenPushesNothing() {
        quiche.facts = facts(spares = 0, lowest = LEFT)
        own.topUp(PushTurn.Held)
        assertEquals(emptyList(), quiche.issued)
    }

    /**
     * A probe the peer answered on an id of ours whose answer never arrived: quiche shows that id spare, so the abandoned
     * probe counts it as taken, and one id goes out; once made up for, a spare is a spare again.
     */
    @Test
    fun anAbandonedProbeCountsOneIdThePeerMayHoldUnseen() {
        quiche.facts = facts(spares = 1, lowest = LEFT)
        own.abandoned()
        own.landed()
        assertEquals(listOf(true), quiche.issued, "the probe's id may be the peer's only one")
        own.landed()
        assertEquals(listOf(true), quiche.issued, "one abandoned probe owes one id")
    }

    private fun facts(
        spares: Int,
        lowest: Int,
        full: Boolean = false,
    ): OwnIdFacts {
        var bits = CARRYING_SEQ or ACTIVE_KNOWN or (spares.toLong() shl 40)
        if (lowest != UNKNOWN) bits = bits or (lowest.toLong() shl 20) or LOWEST_KNOWN
        if (full) bits = bits or FULL
        return OwnIdFacts(bits)
    }

    private companion object {
        const val CARRYING_SEQ = 3L
        const val CARRYING = 3
        const val LEFT = 1
        const val UNKNOWN = -1
        const val ACTIVE_KNOWN = 1L shl 60
        const val LOWEST_KNOWN = 1L shl 61
        const val FULL = 1L shl 62
    }
}

/** quiche as far as a client's own ids read it: scripted facts, no room for spares, and each new_scid's retire_if_needed. */
private class ScriptedIds(
    stub: StubQuicheApi = StubQuicheApi(),
) : QuicheApi by stub {
    var facts = OwnIdFacts.UNKNOWN
    var refuse = false
    val issued = ArrayList<Boolean>()
    private var next = 1L

    override fun connOwnIds(conn: QuicheConn): OwnIdFacts = facts

    override fun connScidsLeft(conn: QuicheConn): Long = 0L

    override fun connNewScid(
        conn: QuicheConn,
        scidAddr: Long,
        scidLen: Int,
        resetTokenAddr: Long,
        retireIfNeeded: Boolean,
        seqOut: Long,
    ): Int {
        if (refuse) return ID_LIMIT
        issued += retireIfNeeded
        UnsafeMemory.putLong(seqOut, next++)
        facts = OwnIdFacts(facts.bits + (1L shl 40))
        return 0
    }

    private companion object {
        const val ID_LIMIT = -14
    }
}
