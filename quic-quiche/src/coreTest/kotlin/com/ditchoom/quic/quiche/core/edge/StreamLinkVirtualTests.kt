@file:OptIn(InternalIoApi::class, InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.io.ByteLink
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LentWrites
import com.ditchoom.io.LetGo
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.writeAll
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.Gone
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicLinkedStream
import com.ditchoom.quic.QuicStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamSide
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import com.ditchoom.quic.acceptEachStream
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.QuicheApi
import com.ditchoom.quic.quiche.QuicheConn
import com.ditchoom.quic.quiche.StreamSendStep
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.read
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.tuning.FlowControl
import com.ditchoom.quic.tuning.InitialCongestionWindow
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.yield
import kotlin.coroutines.resume
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A stream's link inside its connection, its peer's moves and the connection's end put in a chosen order on the virtual pair. */
class StreamLinkVirtualTests {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(QuicCertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(10.minutes) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())
            .withFlowControl(FlowControl.Default.withInitialMaxStreamDataBidiRemote(WINDOW.bytes))

    @Test
    fun aReadIsAnsweredInTheTurnThatBringsTheBytes() =
        linked { link, peer ->
            val got = Reads()
            pump { while (got.end == null) link.read(got.into(64), got) }
            pair.runFor(pair.oneWay * 2)
            peer.write(1, 2, 3)
            pair.runUntil { got.bytes.size == 3 }
            // The peer's datagram and the read are one turn: no pass of the client's loop lies between them.
            assertEquals(listOf<Byte>(1, 2, 3), got.bytes)
            peer.finish()
            pair.runUntil { got.end != null }
            assertEquals(FINISHED, got.end)
        }

    /** quiche cannot show a byte twice: the part of a frame that came is the pump's, and the rest joins it in the same memory. */
    @Test
    fun aFrameThatStopsInTheMiddleIsJoinedInThePumpsOwnMemory() =
        linked { link, peer ->
            val frame = BufferFactory.deterministic().allocate(64.bytes)
            val got = Reads()
            pump {
                while (frame.position() < 8) link.read(frame, got)
                got.end = "whole"
            }
            pair.runFor(pair.oneWay * 2)
            peer.write(1, 2, 3)
            pair.runUntil { got.calls == 1 }
            pair.runFor(pair.oneWay * 4)
            assertEquals(3, frame.position(), "the half frame is where the pump put it")
            peer.write(4, 5, 6, 7, 8)
            pair.runUntil { got.end != null }
            frame.resetForRead()
            assertEquals((1..8).map { it.toByte() }, List(8) { frame.readByte() })
            frame.freeIfNeeded()
        }

    /** Bytes the pump did not ask for stay with quiche; the connection's end hands them on, and only then says itself. */
    @Test
    fun theConnectionsEndComesAfterTheBytesThePumpHadNotAskedFor() =
        linked { link, peer ->
            val go = CompletableDeferred<Unit>()
            val got = Reads()
            pump {
                link.read(got.into(2), got)
                go.await()
                while (got.end == null) link.read(got.into(2), got)
            }
            pair.runFor(pair.oneWay * 2)
            peer.write(1, 2, 3, 4, 5)
            pair.runUntil { got.calls == 1 }
            pair.runFor(pair.oneWay * 2)
            peer.connection.closeNow(QuicError.ApplicationError(7))
            pair.runUntil { client.end() is EdgeEnd.Ended }
            assertEquals(listOf<Byte>(1, 2), got.bytes, "the pump asked once")
            go.complete(Unit)
            pair.runUntil { got.end != null }
            assertEquals((1..5).map { it.toByte() }, got.bytes)
            assertTrue(got.end!!.contains("PeerClosed"), "the peer's close is the end: ${got.end}")
        }

    /** The answer of a parked read calls [ByteLink.stop], which would answer the same read again. */
    @Test
    fun aStopInsideAParkedReadsAnswerLeavesItOneAnswer() =
        linked { link, peer ->
            val told = ArrayList<String>()
            var resumed = 0
            val stops =
                object : LinkReads {
                    override fun bytes(count: Int) {
                        told += "bytes $count"
                        link.stop(RawCode(5))
                    }

                    override fun finished() {
                        told += FINISHED
                    }

                    override fun ended(end: End) {
                        told += end.toString()
                    }
                }
            pump {
                link.read(BufferFactory.deterministic().allocate(64.bytes), stops)
                resumed++
            }
            pair.runFor(pair.oneWay * 2)
            peer.write(1, 2, 3)
            pair.runUntil { resumed > 0 }
            pair.runFor(pair.oneWay * 2)
            assertEquals(listOf("bytes 3"), told)
            assertEquals(1, resumed)
        }

    @Test
    fun aParkedReadHearsTheConnectionsEnd() =
        linked { link, peer ->
            val got = Reads()
            pump { while (got.end == null) link.read(got.into(8), got) }
            pair.runFor(pair.oneWay * 2)
            peer.connection.closeNow(QuicError.ApplicationError(7))
            pair.runUntil { got.end != null }
            assertTrue(got.end!!.contains("PeerClosed"), got.end)
        }

    @Test
    fun aWriteWaitsForTheWindowAndGoesOnWhenThePeerReads() =
        linked { link, peer ->
            val wrote = Writes()
            pump { link.writeAll(listOf(bytes(WINDOW * 3)), wrote) }
            pair.runFor(pair.oneWay * 8)
            assertEquals(null, wrote.told, "the window holds a third of it")
            var read = 0
            launch {
                while (read < WINDOW * 3) {
                    peer.stream.receive.seam
                        .read { read += it.remaining() }
                }
            }
            pair.runUntil { wrote.told != null }
            assertEquals(WRITTEN, wrote.told)
            pair.runUntil { read == WINDOW * 3 }
        }

    /**
     * The owner of the memory gives the write up while the peer's window is full. The link says at once that it reads none of it any more, the owner
     * writes other bytes there, and the peer reads what was written first: in the middle of a segment, and with one not begun behind it.
     */
    @Test
    fun aWriteThatWaitsForThePeerLetsGoOfItsMemoryAtOnce() =
        linked { link, peer ->
            val first = bytes(WINDOW + 100) as PlatformBuffer
            val second = bytes(WINDOW) as PlatformBuffer
            val wrote = Writes()
            val writes = LentWrites(link, BufferFactory.deterministic())
            pump { writes.writeAll(listOf(first, second), wrote) }
            pair.runFor(pair.oneWay * 8)
            assertEquals(null, wrote.told, "the window holds a part of it")
            val answers = ArrayList<LetGo>()
            pump {
                answers += writes.letGo(first)
                answers += writes.letGo(second)
            }
            pair.runFor(pair.oneWay)
            assertEquals(listOf(LetGo.Now, LetGo.Now), answers)
            for (lent in listOf(first, second)) {
                lent.resetForWrite()
                repeat(lent.remaining()) { lent.writeByte(OTHER) }
            }
            val read = ArrayList<Byte>()
            launch {
                while (read.size < WINDOW * 2 + 100) {
                    peer.stream.receive.seam
                        .read { while (it.hasRemaining()) read += it.readByte() }
                }
            }
            pair.runUntil { wrote.told != null && read.size == WINDOW * 2 + 100 }
            assertEquals(WRITTEN, wrote.told)
            assertEquals(List(WINDOW + 100) { it.toByte() } + List(WINDOW) { it.toByte() }, read)
            first.freeIfNeeded()
            second.freeIfNeeded()
        }

    @Test
    fun aWriteOfMemoryWithoutAnAddressArrives() =
        linked { link, peer ->
            val wrote = Writes()
            val managed = BufferFactory.managed().allocate(4.bytes)
            repeat(4) { managed.writeByte((it + 1).toByte()) }
            managed.resetForRead()
            pump { link.writeAll(listOf(managed), wrote) }
            val seen = ArrayList<Byte>()
            launch {
                while (seen.size < 4) {
                    peer.stream.receive.seam
                        .read { while (it.remaining() > 0) seen += it.readByte() }
                }
            }
            pair.runUntil { seen.size == 4 }
            assertEquals(listOf<Byte>(1, 2, 3, 4), seen)
            assertEquals(WRITTEN, wrote.told)
        }

    @Test
    fun aReadIntoMemoryWithoutAnAddressIsAnswered() =
        linked { link, peer ->
            val managed = BufferFactory.managed().allocate(8.bytes)
            val got = Reads()
            pump { while (managed.position() < 5) link.read(managed, got) }
            pair.runFor(pair.oneWay * 2)
            peer.write(1, 2, 3)
            pair.runUntil { managed.position() == 3 }
            peer.write(4, 5)
            pair.runUntil { managed.position() == 5 }
            managed.resetForRead()
            assertEquals((1..5).map { it.toByte() }, List(5) { managed.readByte() })
        }

    @Test
    fun aWriteThatWaitsForTheWindowHearsThePeersStop() =
        linked { link, peer ->
            val wrote = Writes()
            pump { link.writeAll(listOf(bytes(WINDOW * 3)), wrote) }
            pair.runFor(pair.oneWay * 4)
            peer.stream.receive.stop(QuicAppErrorCode(9))
            pair.runUntil { wrote.told != null }
            assertEquals(End.PeerReset(QuicAppErrorCode(9)).toString(), wrote.told)
        }

    @Test
    fun aWriteThatWaitsForTheWindowHearsTheConnectionsEnd() =
        linked { link, peer ->
            val wrote = Writes()
            pump { link.writeAll(listOf(bytes(WINDOW * 3)), wrote) }
            pair.runFor(pair.oneWay * 4)
            peer.connection.closeNow(QuicError.ApplicationError(7))
            pair.runUntil { wrote.told != null }
            assertTrue(wrote.told!!.contains("PeerClosed"), wrote.told)
        }

    @Test
    fun thePeersResetEndsAParkedRead() =
        linked { link, peer ->
            val got = Reads()
            pump { while (got.end == null) link.read(got.into(8), got) }
            pair.runFor(pair.oneWay * 2)
            peer.stream.send.reset(QuicAppErrorCode(5))
            pair.runUntil { got.end != null }
            assertEquals(End.PeerReset(QuicAppErrorCode(5)).toString(), got.end)
        }

    @Test
    fun anAbortReachesThePeerAsAResetAndAStopAndAnswersTheParkedRead() =
        linked { link, peer ->
            val got = Reads()
            pump { while (got.end == null) link.read(got.into(8), got) }
            pair.runFor(pair.oneWay * 2)
            pump { link.abort(RawCode(7)) }
            pair.runUntil { got.end != null }
            assertEquals(End.WeReset(RawCode(7)).toString(), got.end)
            var peerRead: Any? = null
            launch {
                peerRead =
                    peer.stream.receive.seam
                        .read { it.remaining() }
                        .fold({ it }, { it.toString() })
            }
            pair.runUntil { peerRead != null }
            assertEquals("PeerReset(${QuicAppErrorCode(7)})", peerRead)
        }

    /** The connection's owner is done with its streams while the pump still runs: the pump hears it as a reset of ours. */
    @Test
    fun theBlocksEndCutsALinkedStream() =
        linked { link, _ ->
            val got = Reads()
            pump { while (got.end == null) link.read(got.into(8), got) }
            pair.runFor(pair.oneWay * 2)
            publicClient.blockEnded()
            pair.runUntil { got.end != null }
            assertTrue(got.end!!.contains("WeReset"), got.end)
        }

    /** A caller that was cancelled closes its link on the way out: the connection keeps no entry for a stream nobody has. */
    @Test
    fun aCancelledPumpLeavesNoStreamBehind() =
        VirtualPair.with(options) { pair ->
            val server = pair.accept().public()
            val client = pair.client.connection.public()
            val serving = launch { server.acceptEachStream { seamOf(this).read { it.remaining() } } }
            var ran = false
            val running =
                launch {
                    val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                    (stream as QuicLinkedStream).onLink { link ->
                        try {
                            link.writeAll(listOf(bytes(1)), Writes())
                            ran = true
                            awaitCancellation()
                        } finally {
                            link.close()
                        }
                    }
                }
            pair.runUntil { ran }
            running.cancel()
            pair.runUntil { running.isCompleted }
            pair.runFor(pair.oneWay * 6)
            var next = false
            launch { next = client.open().let { true } }
            pair.runUntil { next }
            assertEquals(1, client.plainListed(), "the next open finds the pump's stream done, and lists itself alone")
            serving.cancel()
        }

    @Test
    fun aLinkUsedOffItsConnectionIsRefused() =
        linked { link, peer ->
            peer.write(1)
            pair.runFor(pair.oneWay * 4)
            assertFailsWith<OutsideItsConnection> { link.writeAll(listOf(bytes(1)), Writes()) }
        }

    /** Steps that never run out leave the thread at the loop's turn: its other connections, and this one's output, come next. */
    @Test
    fun stepsThatDoNotEndLeaveTheThreadWhenTheLoopsTurnIsSpent() =
        linked { _, _ ->
            val ofOnePass = mostStepsOfOnePass(200) { pair.clock.at = Nanos(pair.clock.at.value + 10_000L) }
            assertTrue(ofOnePass in 1..6, "$ofOnePass steps of 10 us in one pass of the loop, whose turn is 50 us")
        }

    /** The same on a clock that does not move: the count of steps ends the turn. */
    @Test
    fun stepsTooManyToTimeLeaveTheThreadAtTheirCount() =
        linked { _, _ ->
            val ofOnePass = mostStepsOfOnePass(4 * InsideLane.TURN_STEPS) { }
            assertTrue(ofOnePass in 1..InsideLane.TURN_STEPS + 1, "$ofOnePass steps in one pass of the loop")
        }

    /** Many links, each with a little to do: together they have the pass one busy link has. */
    @Test
    fun theStepsOfManyLinksShareOnePass() =
        linked { _, _ ->
            val links = 12
            val turns = PassSteps(pair)
            val core = pair.client.connection
            val running =
                List(links) {
                    pump {
                        repeat(10) {
                            turns.step(10_000L)
                            // Resumed by work the connection finds, as a link's room or bytes do: each is a turn of its own.
                            suspendCancellableCoroutine { waiting -> core.handToLoop(ResumeWork(waiting)) }
                        }
                    }
                }
            pair.runUntil { running.all { it.isCompleted } }
            assertEquals(links * 10, turns.ran)
            assertTrue(turns.most in 1..6, "${turns.most} steps of 10 us in one pass of the loop, whose turn is 50 us")
        }

    /** A thread that resumes a coroutine of the lane whenever the lane has none left: each is a new turn, in the same pass. */
    @Test
    fun stepsHandedInOneByOneFromOutsideShareOnePass() =
        linked { _, _ ->
            val turns = PassSteps(pair)
            val core = pair.client.connection
            val running =
                pump {
                    repeat(200) {
                        turns.step(10_000L)
                        // Resumed by work the connection finds before it leaves, not by a step of the lane.
                        suspendCancellableCoroutine { waiting -> core.handToLoop(ResumeWork(waiting)) }
                    }
                }
            pair.runUntil { running.isCompleted }
            assertTrue(turns.most in 1..6, "${turns.most} steps of 10 us in one pass of the loop, whose turn is 50 us")
        }

    /** The other way round: a lane that never runs dry keeps no work of its connection, and no later step of its own, waiting. */
    @Test
    fun aLaneAlwaysSpentStillServesItsConnectionAndItsLaterSteps() =
        linked { link, peer ->
            var busy = true
            val spinning =
                pump {
                    while (busy) {
                        pair.clock.at = Nanos(pair.clock.at.value + 10_000_000L)
                        yield()
                    }
                }
            pair.runFor(1.milliseconds)
            val got = Reads()
            launch { peer.write(1, 2, 3) }
            val reading = pump { link.read(got.into(8), got) }
            pair.runUntil(1.seconds) { reading.isCompleted }
            assertEquals(listOf<Byte>(1, 2, 3), got.bytes)
            busy = false
            pair.runUntil { spinning.isCompleted }
        }

    /** The steps the client's loop ran, and the most of them in one pass. */
    private class PassSteps(
        private val pair: VirtualPair,
    ) {
        var most = 0
            private set
        var ran = 0
            private set
        private var pass = -1L
        private var ofPass = 0

        /** One step, which works for [nanos]. */
        fun step(nanos: Long) {
            val now = pair.client.loop.counts.passes
            if (now != pass) ofPass = 0
            pass = now
            most = maxOf(most, ++ofPass)
            ran++
            pair.clock.at = Nanos(pair.clock.at.value + nanos)
        }
    }

    private class ResumeWork(
        private val waiting: CancellableContinuation<Unit>,
    ) : ConnWork() {
        override fun run(inside: Inside) = waiting.resume(Unit)

        override fun gone(end: ConnEnd) = waiting.resume(Unit)
    }

    /** Runs [steps] steps, each resumed by the one before it and working for [work]: the most the client's loop ran in one pass. */
    private suspend fun Rig.mostStepsOfOnePass(
        steps: Int,
        work: () -> Unit,
    ): Int {
        val counts = pair.client.loop.counts
        var most = 0
        var pass = -1L
        var ofPass = 0
        val running =
            pump {
                repeat(steps) {
                    if (counts.passes != pass) ofPass = 0
                    pass = counts.passes
                    most = maxOf(most, ++ofPass)
                    work()
                    yield()
                }
            }
        pair.runUntil { running.isCompleted }
        return most
    }

    /** Two links write in one turn, the first far more than the other: it may not take the room of the whole connection. */
    @Test
    fun aLargeWriteLeavesRoomForTheOneBesideIt() {
        val gives = Gives()
        linked(
            options
                .withFlowControl(
                    FlowControl.Default
                        .withInitialMaxData(ROOMY.bytes)
                        .withInitialMaxStreamDataBidiRemote(ROOMY.bytes),
                ).withInitialCongestionWindow((InitialCongestionWindow.Packets.of(400) as InitialCongestionWindow.Packets.Made.Ok).window),
            gives::on,
        ) { link, _ ->
            val small = secondLink()
            gives.from { pair.client.loop.counts.passes }
            val wroteLarge = Writes()
            val wroteSmall = Writes()
            pump { link.writeAll(listOf(bytes(1024 * 1024)), wroteLarge) }
            pump { small.writeAll(listOf(bytes(SMALL)), wroteSmall) }
            pair.runUntil(60.seconds) { wroteSmall.told != null && wroteLarge.told != null }
            assertEquals(listOf(WRITTEN, WRITTEN), listOf(wroteLarge.told, wroteSmall.told))
            assertEquals(1024 * 1024 + SMALL, gives.taken.sumOf { it.second })
            assertTrue(gives.mostOfOnePass() <= OUTBOX_CAPACITY, "one pass gave ${gives.mostOfOnePass()} bytes of the large write")
            val before = gives.taken.takeWhile { it.second != SMALL }.sumOf { it.second }
            assertTrue(before <= OUTBOX_CAPACITY, "$before bytes of the large write went before the small one")
        }
    }

    // ---- a stream is one link's or its callers', in both directions ----

    @Test
    fun aStreamThatWasSentOnIsRefusedToALink() =
        opened { stream ->
            launch { stream.send.seam.write(bytes(3), SendEnd.More) }
            pair.runFor(pair.oneWay * 2)
            assertEquals(QuicStreamSide.Write, assertIs<LinkOfUsedStream>(refusal(stream)).side)
        }

    @Test
    fun aStreamWhoseSendingWasEndedIsRefusedToALink() =
        opened { stream ->
            launch { stream.send.closeWrite() }
            pair.runFor(pair.oneWay * 2)
            assertEquals(QuicStreamSide.Write, assertIs<LinkOfUsedStream>(refusal(stream)).side)
        }

    @Test
    fun aStreamWhoseSendingWasResetIsRefusedToALink() =
        opened { stream ->
            stream.send.reset(QuicAppErrorCode(3))
            assertEquals(QuicStreamSide.Write, assertIs<LinkOfUsedStream>(refusal(stream)).side)
        }

    @Test
    fun aStreamThatWasReadIsRefusedToALinkAndStaysItsCallers() =
        opened { stream ->
            launch { stream.receive.seam.read { } }
            pair.runFor(pair.oneWay)
            assertEquals(QuicStreamSide.Read, assertIs<LinkOfUsedStream>(refusal(stream)).side)
            var wrote: StreamWrite? = null
            launch { wrote = stream.send.seam.write(bytes(3), SendEnd.More) }
            pair.runUntil { wrote != null }
            assertIs<StreamWrite.Written>(wrote)
        }

    @Test
    fun aRefusedLinkLeavesTheReadingSideAsItWas() =
        opened { stream ->
            stream.send.reset(QuicAppErrorCode(3))
            assertIs<LinkOfUsedStream>(refusal(stream))
            assertEquals(QuicStreamSide.Write, assertIs<LinkOfUsedStream>(refusal(stream)).side, "the reading side was free again")
        }

    @Test
    fun aSendOnALinksStreamIsToldItsSideIsOver() =
        opened { stream ->
            assertEquals(null, refusal(stream))
            var wrote: StreamWrite? = null
            launch { wrote = stream.send.seam.write(bytes(3), SendEnd.More) }
            pair.runUntil { wrote != null }
            assertEquals<StreamWrite?>(Gone.Finished, wrote)
        }

    /** What a caller still does to a link's stream reaches nobody: the link's bytes arrive whole, and only its own end does. */
    @Test
    fun aCallersResetStopAndSendDoNotReachALinksStream() =
        VirtualPair.with(options) { pair ->
            val server = pair.accept().public()
            val seen = ArrayList<Byte>()
            var peerEnd: String? = null
            var peerSend: StreamWrite? = null
            val serving =
                launch {
                    server.acceptEachStream {
                        val stream = this as QuicStream
                        while (peerEnd == null) {
                            stream.receive.seam
                                .read { while (it.remaining() > 0) seen += it.readByte() }
                                .fold({ }, { peerEnd = it.toString() })
                        }
                        peerSend = stream.send.seam.write(bytes(2), SendEnd.Finish)
                    }
                }
            val got = Reads()
            val wrote = List(3) { Writes() }
            val used = CompletableDeferred<QuicStream>()
            val go = CompletableDeferred<Unit>()
            launch {
                val stream =
                    pair.client.connection
                        .public()
                        .open()
                        .getOrElse { throw AssertionError("no stream: $it") }
                (stream as QuicLinkedStream).onLink { link ->
                    link.writeAll(listOf(bytes(1)), wrote[0])
                    used.complete(stream)
                    go.await()
                    link.writeAll(listOf(bytes(1)), wrote[1])
                    link.finish(wrote[2])
                    while (got.end == null) link.read(got.into(8), got)
                    link.close()
                }
            }
            pair.runUntil { seen.size == 1 }
            val stream = used.await()
            stream.send.reset(QuicAppErrorCode(5))
            stream.receive.stop(QuicAppErrorCode(6))
            assertTrue(stream.send.trySend(bytes(3), Bytes, SendEnd.More) != Outcome.Ok, "a try to send was taken")
            stream.send.tryFinish()
            launch { stream.send.closeWrite() }
            pair.runFor(pair.oneWay * 4)
            go.complete(Unit)
            pair.runUntil { got.end != null && peerEnd != null }
            assertEquals(listOf<Byte>(0, 0), seen, "the link's two bytes and no other")
            assertEquals("PeerFinished", peerEnd)
            assertIs<StreamWrite.Written>(peerSend, "the peer was not told to stop")
            assertEquals(listOf(WRITTEN, WRITTEN, WRITTEN), wrote.map { it.told })
            assertEquals(listOf<Byte>(0, 1), got.bytes)
            assertEquals(FINISHED, got.end)
            serving.cancel()
        }

    // ---- the rig ----------------------------------------------------------------------------------------------------

    /** The other end of the linked stream. */
    private class Peer(
        val stream: QuicStream,
        val connection: CoreConnection,
        private val scope: Rig,
    ) {
        suspend fun write(vararg values: Int) = send(values, SendEnd.More)

        suspend fun finish() = send(intArrayOf(), SendEnd.Finish)

        private suspend fun send(
            values: IntArray,
            end: SendEnd,
        ) {
            val out = BufferFactory.deterministic().allocate(maxOf(values.size, 1).bytes)
            values.forEach { out.writeByte(it.toByte()) }
            out.resetForRead()
            var wrote: StreamWrite? = null
            scope.launch { wrote = stream.send.seam.write(out, end) }
            scope.pair.runUntil { wrote != null }
            out.freeIfNeeded()
            assertIs<StreamWrite.Written>(wrote)
        }
    }

    private class Rig(
        val pair: VirtualPair,
        val client: CoreConnection,
        val publicClient: CoreQuicConnection,
        private val onLane: CoroutineScope,
        private val done: CompletableDeferred<Unit>,
        scope: CoroutineScope,
    ) : CoroutineScope by scope {
        /** Runs [calls] where the link's calls belong, up to their first wait at once. */
        fun pump(calls: suspend CoroutineScope.() -> Unit) = onLane.launch(block = calls)

        /** A second stream of the client's as a link, open until the test ends. */
        suspend fun secondLink(): ByteLink {
            val linked = CompletableDeferred<ByteLink>()
            launch {
                val stream = publicClient.open().getOrElse { throw AssertionError("no stream: $it") }
                (stream as QuicLinkedStream).onLink { link ->
                    linked.complete(link)
                    done.await()
                    link.close()
                }
            }
            pair.runUntil { linked.isCompleted }
            return linked.await()
        }
    }

    /** Runs [body] with a stream's link the client pumps and the server's end of it, whose first byte opened it there. */
    private fun linked(
        options: QuicClientOptions = this.options,
        clientApi: (QuicheApi) -> QuicheApi = { it },
        body: suspend Rig.(ByteLink, Peer) -> Unit,
    ) = VirtualPair.with(options, clientApi = clientApi) { pair ->
        val accepted = pair.accept()
        val server = accepted.public()
        val core = pair.client.connection
        val client = core.public()
        val arrived = CompletableDeferred<QuicStream>()
        val serving = launch { server.acceptEachStream { arrived.complete(this as QuicStream).also { awaitCancellation() } } }
        val linked = CompletableDeferred<Pair<ByteLink, CoroutineScope>>()
        val done = CompletableDeferred<Unit>()
        val pumping =
            launch {
                val stream = client.open().getOrElse { throw AssertionError("no stream: $it") }
                (stream as QuicLinkedStream).onLink { link ->
                    kotlinx.coroutines.coroutineScope {
                        link.writeAll(listOf(bytes(1)), Writes())
                        linked.complete(link to this)
                        done.await()
                        link.close()
                    }
                }
            }
        pair.runUntil { arrived.isCompleted && linked.isCompleted }
        val (link, onLane) = linked.await()
        val stream = arrived.await()
        var first = 0
        launch { stream.receive.seam.read { first = it.remaining() } }
        pair.runUntil { first == 1 }
        val rig = Rig(pair, core, client, onLane, done, this)
        rig.body(link, Peer(stream, accepted, rig))
        done.complete(Unit)
        pair.runUntil { pumping.isCompleted }
        serving.cancel()
    }

    /** Runs [body] on a stream the client opened and did nothing with yet. */
    private fun opened(body: suspend OpenedRig.(QuicStream) -> Unit) =
        VirtualPair.with(options) { pair ->
            val stream = CompletableDeferred<QuicStream>()
            launch {
                stream.complete(
                    pair.client.connection
                        .public()
                        .open()
                        .getOrElse { throw AssertionError("no stream: $it") },
                )
            }
            pair.runUntil { stream.isCompleted }
            OpenedRig(pair, this).body(stream.await())
        }

    private class OpenedRig(
        val pair: VirtualPair,
        scope: CoroutineScope,
    ) : CoroutineScope by scope {
        /** What a link asked of [stream] is refused with, or null when it was given one. */
        suspend fun refusal(stream: QuicStream): Throwable? {
            var refused: Throwable? = null
            val asked =
                launch {
                    try {
                        (stream as QuicLinkedStream).onLink { it.close() }
                    } catch (why: Exception) {
                        refused = why
                    }
                }
            pair.runUntil { asked.isCompleted }
            return refused
        }
    }

    /** What quiche took of each stream, in the order it was given. */
    private class Gives {
        val taken = ArrayList<Pair<Long, Int>>()

        private val byPass = HashMap<Long, Int>()
        private var pass: () -> Long = { 0L }

        /** Counts from here, by the pass that [pass] numbers. */
        fun from(pass: () -> Long) {
            this.pass = pass
            taken.clear()
            byPass.clear()
        }

        /** The most one pass gave that was not the small write. */
        fun mostOfOnePass(): Int = byPass.values.max()

        fun on(real: QuicheApi): QuicheApi =
            object : QuicheApi by real {
                override fun connStreamSendStep(
                    conn: QuicheConn,
                    stream: QuicStreamId,
                    buf: Long,
                    bufLen: Int,
                    fin: Boolean,
                ): StreamSendStep =
                    real.connStreamSendStep(conn, stream, buf, bufLen, fin).also { step ->
                        step.fold(
                            took = {
                                taken += stream.id to it
                                if (it != SMALL) byPass[pass()] = (byPass[pass()] ?: 0) + it
                            },
                            full = { },
                            refused = { _, _ -> },
                        )
                    }
            }
    }

    private fun seamOf(stream: com.ditchoom.quic.QuicIncomingStream) = (stream as QuicStream).receive.seam

    /** What a link's reads told. */
    private class Reads : LinkReads {
        val bytes = ArrayList<Byte>()
        var calls = 0
        var end: String? = null
        private var last: PlatformBuffer? = null

        fun into(room: Int): PlatformBuffer = BufferFactory.deterministic().allocate(room.bytes).also { last = it }

        override fun bytes(count: Int) {
            calls++
            val from = last ?: return
            from.resetForRead()
            assertEquals(count, from.remaining())
            while (from.remaining() > 0) bytes += from.readByte()
            from.freeIfNeeded()
        }

        override fun finished() {
            end = FINISHED
        }

        override fun ended(end: End) {
            this.end = end.toString()
        }
    }

    private class Writes : LinkWrites {
        var told: String? = null

        override fun written() {
            told = WRITTEN
        }

        override fun ended(end: End) {
            told = end.toString()
        }
    }

    private companion object {
        const val WINDOW = 4096
        const val SMALL = 100

        /** No byte of [bytes]' that stands at the end of a window: it counts up. */
        const val OTHER: Byte = -86
        const val ROOMY = 4 * 1024 * 1024
        const val FINISHED = "finished"
        const val WRITTEN = "written"

        fun bytes(size: Int): ReadBuffer =
            BufferFactory.deterministic().allocate(size.bytes).apply {
                repeat(size) { writeByte(it.toByte()) }
                resetForRead()
            }
    }
}
