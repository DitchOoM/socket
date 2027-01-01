package com.ditchoom.http.h2

import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.MiB
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.HttpWatch
import com.ditchoom.http.server.HttpServerOptions
import com.ditchoom.http.server.ServerLimits
import com.ditchoom.http.server.ServerWaits
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * One scripted attack per row of the flood table (RFC 9113 §10.5, the design note §2.6), as byte scripts on a virtual clock: each asserts the
 * GOAWAY code the client sees, the state the server holds afterwards (places, owed frames, header-block bytes) and the fact the observer is told.
 */
class ServerAbuseTest {
    private val recorder = Recorder(1.MiB, WhenFull.DropOldest)

    private val clock =
        object : Clock {
            var reads = 0L

            override fun now(): Nanos = Nanos(++reads)

            override suspend fun sleepUntil(time: Nanos) = Unit
        }

    private fun watched(): HttpWatch =
        HttpWatch.of(
            Watch.of(listOf(Observation.Kept(AllLayers.Debug, recorder)), DrainStart { error("nothing is delivered live") }, clock),
            Where.Link("h2#1"),
        )

    private fun floods(): List<H2Flooded> =
        recorder
            .recording()
            .of(Http2)
            .map { it.fact }
            .filterIsInstance<H2Flooded>()

    private fun refusal(): H2Refused =
        recorder
            .recording()
            .of(Http2)
            .map { it.fact }
            .filterIsInstance<H2Refused>()
            .single()

    private fun limits(change: (H2AbuseLimits) -> H2AbuseLimits): H2ServerSettings =
        H2ServerSettings.Default.withAbuse(change(H2AbuseLimits.Default))

    private fun rst(
        stream: Int,
        code: Long = 8,
    ) = frame(RST_STREAM, 0, stream, int32(code))

    private fun priority(stream: Int) = frame(PRIORITY, 0, stream, bytes(0, 0, 0, 0, 255))

    private fun ping() = frame(PING, 0, 0, ByteArray(8))

    private fun requests(handlers: Int) = ServerRig().log.size + handlers

    private fun List<String>.started() = count { it.startsWith("request ") }

    /** [count] copies of what [make] gives for 0 until [count], joined. */
    private fun repeated(
        count: Int,
        make: (Int) -> ByteArray,
    ): ByteArray {
        val parts = List(count, make)
        val out = ByteArray(parts.sumOf { it.size })
        var at = 0
        for (p in parts) {
            p.copyInto(out, at)
            at += p.size
        }
        return out
    }

    private fun assertGoAway(
        rig: ServerRig,
        frames: List<Frame>,
        code: H2Code,
    ) = assertEquals(code.wire, rig.goAwayCode(frames), "GOAWAY code")

    // ── rapid reset, CVE-2023-44487 ──────────────────────────────────────────────────────────────────────────────

    @Test
    fun rapidResetIsEndedByTheBucketAndLeavesNoPlaceHeld() {
        val rig = ServerRig(watch = watched())
        rig.frames()
        // 10 000 HEADERS + RST_STREAM(CANCEL) pairs in one go, on a clock that does not move.
        rig.feed(repeated(10_000) { get(2 * it + 1, flags = 0) + rst(2 * it + 1) })
        assertGoAway(rig, rig.frames(), H2Code.EnhanceYourCalm)
        val bucket = H2AbuseLimits.Default.resets as H2Rate.Bucket
        assertEquals(bucket.burst + 1, rig.log.started(), "handlers started: the burst, and the reset that found the bucket empty")
        assertEquals(0, rig.server.active, "every place is free again")
        val fact = floods().single { it.row == H2Flood.RapidReset }
        assertEquals(bucket.burst + 1L, fact.count)
        assertEquals(bucket.burst.toLong(), fact.limit)
        assertEquals(H2Violation.Abuse.RapidReset, refusal().refusal)
    }

    @Test
    fun aPlaceIsHeldUntilTheHandlerReturnedSoHandlersNeverPassTheTable() {
        val unmetered = limits { it.withResets(H2Rate.Unlimited) }
        val rig = ServerRig(settings = unmetered, handlers = Handlers.Run, watch = watched())
        rig.frames()
        val table = unmetered.maxConcurrentStreams
        // The attack, a few streams to the turn so the refusals owed are written in between.
        for (turn in 0 until 30) {
            rig.feed(repeated(8) { k -> get(2 * (turn * 8 + k) + 1, flags = 0) + rst(2 * (turn * 8 + k) + 1) })
        }
        val frames = rig.frames()
        assertEquals(table, rig.log.started(), "handlers started never pass the table: a reset does not free the place")
        assertEquals(-1L, rig.goAwayCode(frames), "refusing for want of room is not the peer's abuse")
        assertEquals(table, rig.server.active, "the places held by handlers still running")
        // The first handler returns: its place is free, and the next request gets it.
        rig.server.handlerReturned(H2Stream(1))
        assertEquals(table - 1, rig.server.active)
        rig.feed(get(2 * 240 + 1, flags = 0))
        assertEquals(table + 1, rig.log.started())
        assertEquals(table, rig.server.active)
    }

    @Test
    fun withoutTheAccountingTheSameAttackStartsEveryHandler() {
        val onReset = limits { it.withResets(H2Rate.Unlimited).withResetAccounting(ResetAccounting.OnReset) }
        val rig = ServerRig(settings = onReset, handlers = Handlers.Run)
        for (turn in 0 until 30) {
            rig.feed(repeated(8) { k -> get(2 * (turn * 8 + k) + 1, flags = 0) + rst(2 * (turn * 8 + k) + 1) })
        }
        assertEquals(240, rig.log.started(), "what the accounting prevents")
        assertEquals(0, rig.server.active)
    }

    @Test
    fun refusalsPilingInOneTurnAreWrittenOutAsReadingIsHeldAtTheOwedBound() {
        // What was a connection error is now back-pressure (as PING and SETTINGS are): the peer that is read and answered is not an attacker,
        // and the one that is not answered is not read. The rapid-reset bucket (resets, unlimited here) is what counts the attack.
        val rig = ServerRig(settings = limits { it.withResets(H2Rate.Unlimited) }, handlers = Handlers.Run, watch = watched())
        rig.frames()
        rig.feed(repeated(10_000) { get(2 * it + 1, flags = 0) + rst(2 * it + 1) })
        val frames = rig.frames()
        assertEquals(-1L, rig.goAwayCode(frames), "refusing for want of room is not the peer's abuse")
        assertEquals(100, rig.log.started())
        assertEquals(rig.server.slots.size, rig.server.active, "the places a reset does not free")
        assertTrue(floods().all { it.row == H2Flood.ResetsOwed }, "the one fact told is the hold: ${floods()}")
        assertTrue(rig.server.owedCount <= H2Server.OWED_RESETS)
    }

    // ── "MadeYouReset", CVE-2025-8671 ────────────────────────────────────────────────────────────────────────────

    private fun madeYouResetFlood(bad: ByteArray) {
        val rig = ServerRig(watch = watched())
        rig.frames()
        // A malformed request to the turn: each earns a RST_STREAM this side sends, which is the peer's doing.
        for (turn in 0 until 40) {
            rig.feed(repeated(8) { k -> headers(2 * (turn * 8 + k) + 1, END_STREAM, bad) })
            if (rig.h.isEnded || rig.h.hasRefused) break
        }
        assertGoAway(rig, rig.frames(), H2Code.EnhanceYourCalm)
        assertTrue(rig.log.isEmpty(), "a malformed request never reaches a handler: ${rig.log}")
        assertEquals(0, rig.server.active)
        val bucket = H2AbuseLimits.Default.resets as H2Rate.Bucket
        val fact = floods().single { it.row == H2Flood.MadeYouReset }
        assertEquals(bucket.burst.toLong(), fact.limit)
        assertEquals(H2Violation.Abuse.MadeYouReset, refusal().refusal)
    }

    @Test
    fun aFloodOfMalformedRequestsEndsTheConnection() = madeYouResetFlood(getBlock + literal("Upper", "case"))

    // ── zero-length headers, CVE-2019-9516 ───────────────────────────────────────────────────────────────────────

    @Test
    fun aFloodOfEmptyFieldNamesIsRefusedAndEndsTheConnection() = madeYouResetFlood(getBlock + literal("", "v"))

    // ── CONTINUATION flood, CVE-2024-27316 ───────────────────────────────────────────────────────────────────────

    private val headBlockOpen = frame(HEADERS, 0, 1, getBlock.copyOf(2))

    @Test
    fun aBlockOfEmptyContinuationsIsCutAtTheCount() {
        val rig = ServerRig(watch = watched())
        rig.frames()
        val most = (H2AbuseLimits.Default.continuations as H2Count.AtMost).count
        rig.feed(headBlockOpen)
        for (i in 0 until most) {
            rig.feed(frame(CONTINUATION, 0, 1))
            assertTrue(
                rig.server.link.block
                    .position() <= rig.server.link.block.capacity,
            )
        }
        assertEquals(-1L, rig.goAwayCode(rig.frames()), "the bound itself is allowed")
        rig.feed(repeated(100_000) { frame(CONTINUATION, 0, 1) })
        assertGoAway(rig, rig.frames(), H2Code.EnhanceYourCalm)
        assertEquals(0, rig.server.link.inBlock, "no block is held")
        val fact = floods().single { it.row == H2Flood.Continuation }
        assertEquals(most + 1L, fact.count)
        assertEquals(most.toLong(), fact.limit)
        assertEquals(H2Violation.Abuse.ContinuationFlood, refusal().refusal)
    }

    @Test
    fun aBlockGrowingPastTheBytesAHeadMayHoldIsCut() {
        // The head bound is 2 KiB: a block may be read up to four times that (a Huffman string written at its worst takes 3.75
        // octets for each octet it decodes to), and no further.
        val rig = ServerRig(options = smallList(), watch = watched())
        rig.frames()
        val most = rig.server.link.blockMost
        assertEquals(4 * 2048 + 64, most)
        rig.feed(headBlockOpen)
        val chunk = ByteArray(4000) { 0 }
        var sent = 2
        while (sent <= most + chunk.size && !rig.h.hasRefused) {
            rig.feed(frame(CONTINUATION, 0, 1, chunk))
            sent += chunk.size
            assertTrue(
                rig.server.link.block
                    .position() <= most,
                "the held bytes never pass the bound",
            )
        }
        assertGoAway(rig, rig.frames(), H2Code.EnhanceYourCalm)
        assertEquals(H2Violation.Abuse.ContinuationBytes, refusal().refusal)
        assertEquals(0, rig.server.link.inBlock)
    }

    @Test
    fun aBlockNotEndedInTimeIsCut() {
        val rig = ServerRig(watch = watched())
        rig.frames()
        rig.feed(headBlockOpen)
        rig.feed(frame(CONTINUATION, 0, 1))
        rig.h.advance(29.seconds.inWholeNanoseconds)
        assertEquals(-1L, rig.goAwayCode(rig.frames()), "still within headWait")
        rig.h.advance(2.seconds.inWholeNanoseconds)
        assertGoAway(rig, rig.frames(), H2Code.EnhanceYourCalm)
        assertEquals(H2Violation.Abuse.HeadTimeout, refusal().refusal)
        assertEquals(0, rig.server.link.inBlock)
    }

    /** What is not whole [ServerWaits.head] after it began, however its octets come. */
    private fun cutInTime(
        first: ByteArray,
        rest: ByteArray,
    ) {
        val rig = ServerRig(watch = watched())
        rig.frames()
        rig.feed(first)
        rig.h.advance(29.seconds.inWholeNanoseconds)
        rig.feed(rest)
        assertEquals(-1L, rig.goAwayCode(rig.frames()), "still within headWait")
        rig.h.advance(1.seconds.inWholeNanoseconds)
        assertGoAway(rig, rig.frames(), H2Code.EnhanceYourCalm)
        assertEquals(H2Violation.Abuse.HeadTimeout, refusal().refusal)
    }

    /** The wait of [ServerWaits.head] is for the peer's slowness: while this side reads nothing (every receive chunk held) it does not run. */
    @Test
    fun aHeadWaitDoesNotRunWhileThisSideDoesNotRead() {
        val rig = ServerRig(watch = watched())
        rig.frames()
        val head = headers(1, END_STREAM, getBlock)
        rig.feed(head.copyOf(10))
        rig.h.advance(20.seconds.inWholeNanoseconds)
        rig.h.starveReads(true)
        // A day, in steps of the wait itself: nothing is cut.
        repeat(2880) { rig.h.advance(30.seconds.inWholeNanoseconds) }
        assertEquals(-1L, rig.goAwayCode(rig.frames()), "no wait of the peer's ran")
        rig.h.starveReads(false)
        // What was left of the wait (10 s) is left: the peer is not cut before it.
        rig.h.advance(9.seconds.inWholeNanoseconds)
        assertEquals(-1L, rig.goAwayCode(rig.frames()), "the 10 s that were left")
        rig.h.advance(2.seconds.inWholeNanoseconds)
        assertGoAway(rig, rig.frames(), H2Code.EnhanceYourCalm)
        assertEquals(H2Violation.Abuse.HeadTimeout, refusal().refusal)
    }

    @Test
    fun aHeadReadAfterTheStarvingIsServed() {
        val rig = ServerRig(watch = watched())
        rig.frames()
        val head = headers(1, END_STREAM, getBlock)
        rig.feed(head.copyOf(10))
        rig.h.starveReads(true)
        rig.h.advance(3600.seconds.inWholeNanoseconds)
        rig.h.starveReads(false)
        rig.feed(head.copyOfRange(10, head.size))
        rig.h.advance(60.seconds.inWholeNanoseconds)
        assertEquals(-1L, rig.goAwayCode(rig.frames()), "the head was whole, nothing is under way")
        assertEquals("request 1 GET /", rig.log.first())
    }

    @Test
    fun aWaitThatRanOutBeforeThisSideStoppedReadingIsCut() {
        val rig = ServerRig(watch = watched())
        rig.frames()
        val head = headers(1, END_STREAM, getBlock)
        rig.feed(head.copyOf(10))
        rig.h.advance(31.seconds.inWholeNanoseconds)
        rig.h.starveReads(true)
        assertGoAway(rig, rig.frames(), H2Code.EnhanceYourCalm)
    }

    /** The payload of DATA is read as it comes: the wait for the header of the frame, which came in parts, ends with the header. */
    @Test
    fun aDataHeaderThatCameInPartsLeavesNoWaitForItsPayload() {
        val rig = ServerRig(watch = watched())
        rig.frames()
        rig.feed(headers(1, 0, getBlock))
        val data = frame(DATA, 0, 1, ByteArray(100))
        rig.feed(data.copyOf(5))
        rig.h.advance(10.seconds.inWholeNanoseconds)
        rig.feed(data.copyOfRange(5, 30))
        rig.h.advance(60.seconds.inWholeNanoseconds)
        assertEquals(-1L, rig.goAwayCode(rig.frames()), "the payload that has not come is no frame that began")
    }

    /** A frame that is whole and that this side holds back (answers owed) is no wait for the peer: what was armed for its parts is gone. */
    @Test
    fun aFrameHeldBackAtTheOwedBoundLeavesNoWaitForTheRestOfIt() {
        val rig = ServerRig(room = 60, watch = watched())
        rig.h.room(0)
        rig.feed(repeated(H2AbuseLimits.Default.owedControl) { ping() })
        rig.feed(ping().copyOf(5))
        rig.h.advance(10.seconds.inWholeNanoseconds)
        rig.feed(ping().copyOfRange(5, ping().size))
        assertEquals(Want.Hold, rig.h.lastWant)
        // The stall wait of the hold ends the connection, and not the wait for the parts.
        rig.h.advance((ServerWaits.Default.write.toDuration() + 1.seconds).inWholeNanoseconds)
        assertTrue(rig.h.hasRefused || rig.h.isEnded, "the stall wait of the hold passed")
        assertEquals(H2Violation.Abuse.ResetsOwed, refusal().refusal, "the head wait ended a connection that this side was holding")
    }

    @Test
    fun aFrameNotWholeInTimeIsCut() {
        val head = headers(1, END_STREAM, getBlock)
        cutInTime(head.copyOf(10), head.copyOfRange(10, head.size - 1))
    }

    @Test
    fun aPartOfAFrameHeaderIsCutInTime() = cutInTime(ping().copyOf(1), ping().copyOfRange(1, 8))

    @Test
    fun aBlocksWaitBeginsWithTheFirstOctetOfItsHeaders() {
        val open = frame(HEADERS, END_STREAM, 1, getBlock.copyOf(1))
        cutInTime(open.copyOf(3), open.copyOfRange(3, open.size) + frame(CONTINUATION, 0, 1))
    }

    @Test
    fun aFrameWholeInTimeEndsItsWaitAndTheNextHasItsOwn() {
        val rig = ServerRig(watch = watched())
        rig.frames()
        val head = headers(1, END_STREAM, getBlock)
        rig.feed(head.copyOf(10))
        rig.h.advance(29.seconds.inWholeNanoseconds)
        rig.feed(head.copyOfRange(10, head.size) + ping().copyOf(5))
        rig.h.advance(29.seconds.inWholeNanoseconds)
        rig.feed(ping().copyOfRange(5, ping().size))
        rig.h.advance(60.seconds.inWholeNanoseconds)
        assertEquals(-1L, rig.goAwayCode(rig.frames()), "nothing is under way")
        assertEquals(listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"), rig.log)
    }

    /** The payload of DATA is content: it comes as slowly as the reads of it allow. */
    @Test
    fun aDataFrameUnderWayIsNotCut() {
        val rig = ServerRig(watch = watched())
        rig.frames()
        rig.feed(headers(1, 0, getBlock))
        rig.feed(data(1, "slow").dropLast(1).toByteArray())
        rig.h.advance(60.seconds.inWholeNanoseconds)
        assertEquals(-1L, rig.goAwayCode(rig.frames()))
    }

    @Test
    fun aHeadInSeveralContinuationsStillWorks() {
        val rig = ServerRig()
        rig.frames()
        rig.feed(frame(HEADERS, END_STREAM, 1, getBlock.copyOf(1)))
        rig.feed(frame(CONTINUATION, 0, 1, getBlock.copyOfRange(1, 2)))
        rig.feed(frame(CONTINUATION, END_HEADERS, 1, getBlock.copyOfRange(2, getBlock.size)))
        assertEquals(listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"), rig.log)
    }

    // ── HPACK: decode and discard, 431 ───────────────────────────────────────────────────────────────────────────

    // A 1500-octet value kept in the table (incremental indexing), then asked for again: `0x7F 0xDD 0x0A` is the length 1500.
    private val bigEntry = bytes(0x40, 1) + ascii("x") + bytes(0x7F, 0xDD, 0x0A) + ByteArray(1500) { 'v'.code.toByte() }
    private val bigRef = bytes(0x80 or 62)

    private fun smallList() =
        HttpServerOptions.Default.withLimits(ServerLimits.Default.withHead(HeadLimits.Default.withMaxHeadBytes(2.KiB)))

    @Test
    fun aSectionOverTheListSizeIsAnsweredWith431AndTheTableStaysInStep() {
        val rig = ServerRig(options = smallList(), watch = watched())
        rig.frames()
        rig.feed(headers(1, END_STREAM, getBlock, bigEntry))
        rig.feed(headers(3, END_STREAM, getBlock, bigRef, bigRef))
        val frames = rig.frames()
        assertEquals(-1L, rig.goAwayCode(frames), "the connection runs on")
        val answered = rig.heads(frames).single { it.first == 3 }
        assertEquals("431", answered.second.single { it.first == ":status" }.second)
        assertTrue(frames.any { it.type == HEADERS && it.stream == 3 && it.flags and END_STREAM != 0 })
        assertEquals(listOf("request 1 GET /", "contentEnded 1 PeerFinished bytes=0"), rig.log.take(2), "stream 3 never reached a handler")
        assertEquals(2, rig.log.size)
        // Stream 5 refers to the same entry once: the table followed the dropped block, so it decodes.
        rig.feed(headers(5, END_STREAM, getBlock, bigRef))
        assertTrue(rig.log.contains("request 5 GET /"), "${rig.log}")
        assertEquals(H2Flood.HeaderList, floods().single().row)
    }

    @Test
    fun aRequestStillBeingSentIsToldToStopAfterItsFourThirtyOne() {
        val rig = ServerRig(options = smallList())
        rig.frames()
        rig.feed(headers(1, END_STREAM, getBlock, bigEntry))
        rig.feed(headers(3, 0, getBlock, bigRef, bigRef))
        val frames = rig.frames()
        assertEquals(
            "431",
            rig
                .heads(frames)
                .single { it.first == 3 }
                .second
                .single { it.first == ":status" }
                .second,
        )
        assertEquals(H2Code.NoError.wire, rig.resetCode(frames, 3), "RFC 9113 §8.1: the client stops sending")
        rig.feed(data(3, "late"))
        assertEquals(-1L, rig.goAwayCode(rig.frames()), "its DATA in flight is dropped")
    }

    // The harness acts as the lane does: with the outlet closed a hold no flush could relieve waits for room, an event or the machine's own
    // deadline, and is not offered again in a loop. What the machine held is what the rows assert.
    private fun holdsUntilTheHostGivesUp(feed: () -> Unit) = feed()

    // ── PING flood, CVE-2019-9512; SETTINGS flood, CVE-2019-9515; internal buffering, CVE-2019-9517 ──────────────

    @Test
    fun aPingFloodWithTheOutletClosedHoldsReadingAtTheOwedBound() {
        val rig = ServerRig(room = 0, watch = watched())
        holdsUntilTheHostGivesUp { rig.feed(repeated(100) { ping() }) }
        val owed = H2AbuseLimits.Default.owedControl
        assertTrue(rig.server.link.pongCount <= owed, "owed ${rig.server.link.pongCount}")
        assertEquals(Want.Hold, rig.h.lastWant)
        assertTrue(rig.h.held > 0, "the rest stays unread: the sender is pushed back")
        val fact = floods().single { it.row == H2Flood.Ping }
        assertEquals(owed.toLong(), fact.limit)
        // The outlet opens: what was owed is written, then reading goes on, a turn at a time, never more than the bound owed.
        rig.h.room(1 shl 20)
        assertEquals(100, rig.frames().count { it.type == PING && it.flags and ACK != 0 })
        assertEquals(0L, rig.h.held)
    }

    @Test
    fun readingHeldAndNothingWrittenForTheStallWaitEndsTheConnection() {
        // A peer that sends and never reads: the outlet stays closed, so reading is held at the bound. That cannot last for good.
        // Room for the preface only: the connection is open, then the outlet is closed.
        val rig = ServerRig(room = 60, watch = watched())
        rig.h.room(0) // what is left of the 60 octets could still take a small frame: the outlet is closed now
        holdsUntilTheHostGivesUp { rig.feed(repeated(100) { ping() }) }
        val wait = ServerWaits.Default.write.toDuration()
        rig.h.advance((wait - 1.seconds).inWholeNanoseconds)
        assertTrue(!rig.h.hasRefused && !rig.h.isEnded, "still within the wait")
        rig.h.advance(2.seconds.inWholeNanoseconds)
        assertTrue(
            rig.h.hasRefused || rig.h.isEnded,
            "the wait passed with the owed answers unwritten: the connection ends; ${rig.server.link} hold=${rig.server.link.holdTold} at=${rig.server.link.holdAt} now=${rig.server.link.nowRaw} pongs=${rig.server.link.pongCount} want=${rig.h.lastWant}",
        )
        assertEquals(H2Code.EnhanceYourCalm, rig.server.link.failCode)
        assertEquals(H2Violation.Abuse.ResetsOwed, refusal().refusal)
    }

    @Test
    fun aSettingsFloodWithTheOutletClosedHoldsReadingAtTheOwedBound() {
        val rig = ServerRig(room = 0, watch = watched())
        holdsUntilTheHostGivesUp { rig.feed(repeated(100) { settings() }) }
        val owed = H2AbuseLimits.Default.owedControl
        assertTrue(rig.server.link.acksOwed <= owed, "owed ${rig.server.link.acksOwed}")
        assertEquals(Want.Hold, rig.h.lastWant)
        assertTrue(rig.h.held > 0)
        assertEquals(owed.toLong(), floods().single { it.row == H2Flood.Settings }.limit)
        rig.h.room(1 shl 20)
        // one ACK for the hello's SETTINGS and one for each of the 100
        assertEquals(101, rig.frames().count { it.type == SETTINGS && it.flags and ACK != 0 })
    }

    @Test
    fun aClientThatNeverReadsCannotMakeTheServerQueueResponses() {
        val rig = ServerRig(room = 0, respond = Respond.Empty, watch = watched())
        // Nothing can be written, so the places fill and the refusals owed reach their bound: reading is held there (as for PING), the
        // places and the refusals owed stay bounded, and no more is queued.
        holdsUntilTheHostGivesUp {
            for (turn in 0 until 40) {
                rig.feed(repeated(8) { k -> get(2 * (turn * 8 + k) + 1) })
                assertTrue(rig.server.active <= 100)
                assertTrue(rig.server.owedCount <= H2Server.OWED_RESETS)
                assertTrue(rig.server.link.pongCount <= H2AbuseLimits.Default.owedControl)
            }
        }
        assertTrue(rig.server.active <= 100)
        assertTrue(rig.server.owedCount <= H2Server.OWED_RESETS)
        assertEquals(Want.Hold, rig.h.lastWant)
        assertTrue(rig.h.held > 0, "the rest stays unread: the sender is pushed back")
        // The outlet opens: what was owed is written, and the connection was never at fault.
        rig.h.room(1 shl 20)
        assertEquals(-1L, rig.goAwayCode(rig.frames()))
    }

    // ── RST_STREAM flood, CVE-2019-9514 ──────────────────────────────────────────────────────────────────────────

    @Test
    fun framesOnAResetStreamFloodingTheResetsOwedEndTheConnection() {
        val rig = ServerRig(watch = watched())
        rig.feed(get(1, flags = 0) + rst(1))
        rig.frames()
        rig.feed(repeated(8) { data(1, "x") })
        assertEquals(8, rig.frames().count { it.type == RST_STREAM && it.stream == 1 }, "eight owed fit in a turn")
        rig.feed(repeated(9) { data(1, "x") })
        assertGoAway(rig, rig.frames(), H2Code.EnhanceYourCalm)
        assertEquals(H2Flood.ResetsOwed, floods().single { it.row == H2Flood.ResetsOwed }.row)
    }

    // ── empty frames, CVE-2019-9518 ──────────────────────────────────────────────────────────────────────────────

    @Test
    fun aMicrosecondStreamOfEmptyDataEndsTheConnection() {
        val rig = ServerRig(watch = watched())
        rig.frames()
        rig.feed(post(1))
        rig.feed(repeated(10_000) { data(1, "") })
        assertGoAway(rig, rig.frames(), H2Code.EnhanceYourCalm)
        val bucket = H2AbuseLimits.Default.emptyFrames as H2Rate.Bucket
        val fact = floods().single { it.row == H2Flood.EmptyFrames }
        assertEquals(bucket.burst + 1L, fact.count)
        assertEquals(H2Violation.Abuse.EmptyFrames, refusal().refusal)
        assertEquals(0, rig.server.active)
    }

    @Test
    fun emptyDataAtAnOrdinaryPaceIsNotAbuse() {
        val rig = ServerRig()
        rig.frames()
        rig.feed(post(1))
        repeat(500) {
            rig.feed(data(1, ""))
            rig.h.advance(20.milliseconds.inWholeNanoseconds)
        }
        assertEquals(-1L, rig.goAwayCode(rig.frames()))
    }

    // ── resource loop, CVE-2019-9513 ─────────────────────────────────────────────────────────────────────────────

    @Test
    fun aPriorityFloodIsCountedAndEndsTheConnection() {
        val rig = ServerRig(watch = watched())
        rig.frames()
        rig.feed(repeated(10_000) { priority(1) })
        assertGoAway(rig, rig.frames(), H2Code.EnhanceYourCalm)
        val bucket = H2AbuseLimits.Default.priorityFrames as H2Rate.Bucket
        assertEquals(bucket.burst + 1L, floods().single { it.row == H2Flood.Priority }.count)
        assertEquals(H2Violation.Abuse.PriorityFlood, refusal().refusal)
    }

    // ── data dribble, CVE-2019-9511 ──────────────────────────────────────────────────────────────────────────────

    @Test
    fun aWindowOpenedOneOctetAtATimeIsWaitedOutThenTheStreamIsReset() {
        val tiny = ascii(PREFACE) + settings(0x4 to 1L) + settingsAck
        val rig = ServerRig(hello = tiny, respond = Respond.With("x".repeat(10_000)), watch = watched())
        rig.frames()
        rig.feed(get(1))
        var written = rig.frames()
        assertTrue(written.any { it.type == HEADERS && it.stream == 1 })
        // 500 WINDOW_UPDATEs of one octet each: the few small frames the bucket holds go out, then writes wait for a larger window.
        repeat(500) {
            rig.feed(frame(WINDOW_UPDATE, 0, 1, int32(1)))
            written = written + rig.frames()
        }
        val small = written.count { it.type == DATA }
        assertTrue(small <= (H2AbuseLimits.Default.smallFrames as H2Rate.Bucket).burst, "$small small frames of 500 updates")
        // A window of a useful size is used.
        rig.feed(frame(WINDOW_UPDATE, 0, 1, int32(2048)))
        val data = rig.frames().filter { it.type == DATA }
        assertTrue(data.isNotEmpty() && data.all { it.payload.size >= H2AbuseLimits.Default.minDataFrame.inWholeBytes }, "$data")
        // A peer that never opens one is let go of: the stream is reset, the connection stays.
        rig.feed(get(3))
        rig.frames()
        repeat(3) {
            rig.feed(frame(WINDOW_UPDATE, 0, 3, int32(1)))
            rig.frames()
        }
        rig.h.advance((ServerWaits.Default.write.toDuration() + 1.seconds).inWholeNanoseconds)
        val after = rig.frames()
        assertEquals(H2Code.EnhanceYourCalm.wire, rig.resetCode(after, 3))
        assertEquals(-1L, rig.goAwayCode(after))
        assertTrue(floods().any { it.row == H2Flood.WindowStall })
        rig.feed(frame(PING, 0, 0, ByteArray(8)))
        assertTrue(rig.frames().any { it.type == PING && it.flags and ACK != 0 }, "the connection lives")
    }

    // ── the options ───────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun theOptionsRefuseTheValuesThatMeanNothing() {
        val d = H2AbuseLimits.Default
        for (bad in listOf<() -> Any>({
            d.withOwedControl(0)
        }, { d.withMinDataFrame(com.ditchoom.buffer.ByteCount.ZERO) }, { H2Count.AtMost(0) })) {
            assertIs<com.ditchoom.sansio.LimitOutOfRange>(runCatching { bad() }.exceptionOrNull())
        }
        assertIs<com.ditchoom.sansio.LimitOutOfRange>(runCatching { H2Rate.Bucket(0, 1) }.exceptionOrNull())
        assertNotNull(H2ServerSettings.Default.abuse)
    }
}
