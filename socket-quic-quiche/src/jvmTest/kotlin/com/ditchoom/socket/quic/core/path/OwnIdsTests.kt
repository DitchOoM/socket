package com.ditchoom.socket.quic.core.path

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.socket.quic.QuicheApi
import com.ditchoom.socket.quic.QuicheConn
import com.ditchoom.socket.quic.RETIRED_SCID_SLOT_BYTES
import com.ditchoom.socket.quic.StubQuicheApi
import com.ditchoom.socket.quic.core.life.QuicheConnRef
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A client's own ids against quiche's `cid.rs` as [QuicheCids] models it, the peer taking them in order, one per path it
 * answers on. At the peer's `active_connection_id_limit` with none of ours unused, a landing pushes out the lowest id a
 * left path holds (RFC 9000 §5.1.1, §5.1.2); never the one the carrying path uses.
 */
class OwnIdsTests {
    private val cids = QuicheCids()
    private val own = OwnIds(QuicheConnRef(cids, QuicheConn(1L)), IdIssuer(BufferFactory.Default), Random(7), BufferFactory.Default)

    @AfterTest
    fun free() = own.free()

    /** Limit 2: the landing leaves the handshake id at the peer and no spare, so one id goes out asking for it, once. */
    @Test
    fun aLandingAtThePeersLimitPushesTheLeftPathsIdOutOnce() {
        start(limit = 2)
        move()
        assertEquals(listOf(2L), cids.pushes, "the left path's id was never pushed out")
        assertEquals(1L, cids.retirePriorTo, "Retire Prior To covers the handshake id the left path holds")
        own.topUp()
        own.topUp()
        assertEquals(listOf(2L), cids.pushes, "one left path owes one id, not one per serve")
    }

    /** Limit 8: the peer holds six ids of ours no path uses, so the next move has one, and nothing is pushed. */
    @Test
    fun nothingIsPushedWhileThePeerHoldsAnIdOfOursNoPathUses() {
        start(limit = 8)
        move()
        assertEquals(emptyList(), cids.pushes)
        assertEquals(0L, cids.retirePriorTo)
    }

    /**
     * s2n-quic retires the handshake id unasked, yet keeps the ids its left paths hold: once every id of ours is linked,
     * the landing pushes the lowest left path's id out, never the carrying one.
     */
    @Test
    fun aPeerThatRetiredTheHandshakeIdUnaskedStillGetsALeftPathsIdPushedOutOnceNoneIsUnused() {
        start(limit = 3)
        cids.peerRetires(0)
        own.topUp()
        move()
        move()
        assertEquals(emptyList(), cids.pushes, "after two moves the peer still holds an unused id of ours")
        move()
        assertEquals(1, cids.pushes.size, "no id of ours unused, yet nothing was pushed: ${cids.live()}")
        assertEquals(2L, cids.retirePriorTo, "Retire Prior To asks for id 1, the first left path's, and not id 3, the carrying one")
    }

    /**
     * mvfst (run 45763399479): asked to retire our id 0 after four moves, it retires id 3 instead, a path it left. The
     * new id is the spare for move 5, and the push after it asks for id 1, never 4 or 5.
     */
    @Test
    fun aRetirementOtherThanTheOneAskedForStillLeavesTheNextPushOnALeftPath() {
        start(limit = 5)
        repeat(4) { move() }
        assertEquals(1L, cids.retirePriorTo)
        cids.peerRetires(3)
        own.topUp()
        assertEquals(1, cids.pushes.size, "id 5 is the spare move 5 takes: nothing more is owed")
        move()
        assertEquals(2, cids.pushes.size)
        assertEquals(2L, cids.retirePriorTo, "the second push asks for id 1, the lowest left path's")
    }

    /**
     * kwik and quinn retire our handshake id unasked, and the same datagram frees the slot a new id fills: read before the
     * issue, the retirement leaves Retire Prior To where it was, and the moves after it push nothing until none is unused.
     */
    @Test
    fun aRetirementReadOnTheServeThatIssuesTheIdItMakesRoomForIsUnasked() {
        start(limit = 3)
        move()
        cids.peerRetires(0)
        own.topUp()
        assertEquals(listOf(1L, 2L, 3L), cids.live(), "id 3 fills the handshake id's slot as a spare")
        assertEquals(emptyList(), cids.pushes)
        move()
        assertEquals(emptyList(), cids.pushes, "id 3 is still unused at the peer")
        move()
        assertEquals(2L, cids.retirePriorTo, "the push asks for id 1, the lowest left path's")
    }

    /** The retirement a Retire Prior To asked for: the push left a spare, and the next push asks for the next left path's id. */
    @Test
    fun theRetirementAskedForMovesThePushOnToTheNextLeftPath() {
        start(limit = 5)
        repeat(4) { move() }
        cids.peerRetires(0)
        own.topUp()
        assertEquals(1, cids.pushes.size)
        move()
        assertEquals(2, cids.pushes.size)
        assertEquals(2L, cids.retirePriorTo)
    }

    /**
     * A path validated but never landed on (its socket lost, quiche back on the old path): the lowest id is the carrying
     * path's own, and nothing is pushed out.
     */
    @Test
    fun theCarryingPathsIdIsNeverPushedOut() {
        start(limit = 2)
        own.validated()
        own.topUp()
        assertEquals(emptyList(), cids.pushes, "the lowest id is the one the carrying path uses")
        assertEquals(0L, cids.retirePriorTo)
    }

    /**
     * The handshake id pushed out, the peer answers a probe on the new id and the landing is lost: the left path's id is
     * already asked for, the lowest one not asked for is the carrying path's own, and nothing more is pushed.
     */
    @Test
    fun anIdAlreadyAskedForLeavesTheCarryingPathsIdTheLowestAndNothingIsPushed() {
        start(limit = 2)
        move()
        own.validated()
        own.topUp()
        assertEquals(1, cids.pushes.size, "the only left path's id was asked for already")
        assertEquals(1L, cids.retirePriorTo, "Retire Prior To never reaches id 1, the carrying path's")
    }

    /**
     * A peer that allows more ids than quiche hands it retires our handshake id unasked, and later answers probes on all
     * our other ids while the connection stays where it landed first: the handshake id is gone, so the lowest id is the
     * carrying path's own, and nothing is pushed.
     */
    @Test
    fun theHandshakeIdThePeerRetiredIsNotTakenForALeftPathsId() {
        start(limit = 16)
        cids.peerRetires(0)
        own.topUp()
        move()
        repeat(7) { own.validated() }
        own.topUp()
        assertEquals((1L..8L).toList(), cids.live(), "no id goes out: at the limit it would ask for id 1, the carrying path's")
    }

    /** Twelve landings against a peer of limit 2 that keeps every path: each pushes the path left before it out. */
    @Test
    fun everyLandingAgainstAPeerOfLimitTwoPushesThePreviousPathOut() {
        start(limit = 2)
        for (move in 1..12) {
            move()
            assertEquals(move.toLong(), cids.retirePriorTo, "move $move")
            cids.peerRetires(move - 1L)
            own.topUp()
        }
        assertEquals(12, cids.pushes.size)
    }

    private fun start(limit: Long) {
        cids.limit = limit
        own.established()
    }

    /** The peer answers a probe on its next id of ours, and the connection lands there. */
    private fun move() {
        own.validated()
        own.landed()
    }
}

/**
 * quiche's `cid.rs` for our source ids, as far as a client's issuing reads it: `new_scid` with its limit and Retire Prior
 * To, `scids_left` against the lesser of the two limits, and the peer's RETIRE_CONNECTION_ID with `retire_scid`'s rule.
 */
private class QuicheCids(
    private val stub: StubQuicheApi = StubQuicheApi(),
) : QuicheApi by stub {
    var limit: Long
        get() = stub.peerActiveConnIdLimit
        set(value) {
            stub.peerActiveConnIdLimit = value
        }
    var retirePriorTo = 0L
        private set

    /** The sequence of each id quiche took at the limit with retire_if_needed: one push-out each. */
    val pushes = ArrayList<Long>()
    private val seqs = mutableListOf(0L)
    private val bytes = mutableMapOf(0L to ByteArray(ID_LEN) { HANDSHAKE_BYTE })
    private val retired = ArrayDeque<ByteArray>()
    private var next = 1L

    fun live(): List<Long> = seqs.toList()

    fun peerRetires(seq: Long) {
        seqs.remove(seq)
        retired.addLast(bytes.getValue(seq))
        retirePriorTo = seqs.filter { it >= retirePriorTo }.minOrNull() ?: retirePriorTo
    }

    override fun connScidsLeft(conn: QuicheConn): Long = maxOf(0L, minOf(limit, LOCAL_LIMIT) - seqs.size)

    override fun connActiveScids(conn: QuicheConn): Int = seqs.size

    override fun connNewScid(
        conn: QuicheConn,
        scidAddr: Long,
        scidLen: Int,
        resetTokenAddr: Long,
        retireIfNeeded: Boolean,
        seqOut: Long,
    ): Int {
        if (seqs.size >= limit) {
            if (!retireIfNeeded) return ID_LIMIT
            retirePriorTo = seqs.filter { it >= retirePriorTo }.min() + 1
            pushes += next
        }
        val seq = next++
        seqs += seq
        bytes[seq] = ByteArray(scidLen) { UnsafeMemory.getByte(scidAddr + it) }
        UnsafeMemory.putLong(seqOut, seq)
        return 0
    }

    override fun connRetiredScids(conn: QuicheConn): Int = retired.size

    override fun connDrainRetiredScids(
        conn: QuicheConn,
        out: Long,
        maxIds: Int,
    ): Int {
        val yielded = retired.size
        var slot = 0
        while (slot < maxIds && retired.isNotEmpty()) {
            val id = retired.removeFirst()
            val at = out + slot.toLong() * RETIRED_SCID_SLOT_BYTES
            UnsafeMemory.putByte(at, id.size.toByte())
            id.forEachIndexed { i, b -> UnsafeMemory.putByte(at + 1 + i, b) }
            slot++
        }
        return yielded
    }

    private companion object {
        const val ID_LEN = 16
        const val HANDSHAKE_BYTE: Byte = 0x5A
        const val LOCAL_LIMIT = 8L
        const val ID_LIMIT = -14
    }
}
