@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class, ReplaysRandomness::class)

package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.InternalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.MessageHandled
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.OrderedRing
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.RandomSource
import com.ditchoom.sansio.RandomUsed
import com.ditchoom.sansio.ReadBack
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.RecordingFile
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.ReplaysRandomness
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.ScrubContents
import com.ditchoom.sansio.Secrets
import com.ditchoom.sansio.SentBytes
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.UploadEnded
import com.ditchoom.sansio.UploadSent
import com.ditchoom.sansio.UploadSource
import com.ditchoom.sansio.UploadStep
import com.ditchoom.sansio.Want
import com.ditchoom.sansio.encode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Where a test protocol's content is offered: the machine's side of an upload. */
private interface Sink {
    fun piece(piece: ByteSegments): Put

    fun finish(trailers: Fields): Put
}

private fun interface Content {
    fun writeTo(sink: Sink)
}

/** Pieces of an upload in order, then the end; a [cancelAfter] below the count stops it before its end. */
private class Pieces(
    private val pieces: List<ByteArray>,
    private val cancelAfter: Int = Int.MAX_VALUE,
) : Content {
    private var next = 0
    private var finished = false

    override fun writeTo(sink: Sink) {
        while (next < pieces.size && next < cancelAfter) {
            val bytes = pieces[next]
            val buffer = BufferFactory.managed().allocate(bytes.size.bytes)
            buffer.writeBytes(bytes, 0, bytes.size)
            buffer.resetForRead()
            val segments = byteSegmentsOfChunk(buffer)
            if (sink.piece(segments) != Put.Taken) {
                segments.close()
                return
            }
            next++
        }
        if (next >= pieces.size && !finished && sink.finish(Fields.Empty) == Put.Taken) finished = true
    }
}

/** What a session that records keeps of [content]: the pieces the connection took, in their turns. */
private class Tapped(
    private val session: Session,
    private val content: Content,
) : Content {
    var seq = Seq(-1)

    override fun writeTo(sink: Sink) {
        if (!session.recordsUploads) return content.writeTo(sink)
        content.writeTo(
            object : Sink {
                override fun piece(piece: ByteSegments): Put {
                    val copy = session.uploadCopy(piece)
                    val put = sink.piece(piece)
                    if (put == Put.Taken) session.uploadSent(seq, copy) else session.uploadDropped(copy)
                    return put
                }

                override fun finish(trailers: Fields): Put {
                    val put = sink.finish(trailers)
                    if (put == Put.Taken) session.uploadEnded(seq, trailers)
                    return put
                }
            },
        )
    }
}

/** What a replayed call offers: the steps the recording holds for its turn. */
private class Replayed(
    private val upload: UploadSource,
) : Content {
    override fun writeTo(sink: Sink) {
        while (true) {
            when (val step = upload.next()) {
                UploadStep.Nothing -> return
                is UploadStep.Piece -> if (sink.piece(step.bytes) == Put.Taken) upload.taken() else return
                is UploadStep.End -> if (sink.finish(step.trailers) == Put.Taken) upload.taken() else return
            }
        }
    }
}

/** How a [FactsProtocol] is flawed, for the proofs that a fact is needed: it is honest unless it says otherwise. */
private enum class Flaw {
    None,

    /** The machine draws from a source of its own, not the session's: nothing records what it drew. */
    DrawsElsewhere,

    /** The machine's ring is made with a wake that is not the session's: nothing records what settles it. */
    RingElsewhere,
}

/** A source that is not the session's: its values depend on how many were drawn before, in the whole process. */
@OptIn(InternalSansIoApi::class)
private object Elsewhere : RandomSource {
    private var counter = 17

    override fun nextInt(): Int = counter++ * 7919

    override fun fill(buffer: WriteBuffer) {
        while (buffer.remaining() > 0) buffer.writeByte((counter++ * 31).toByte())
    }
}

/** A source of known bytes: for a test that scrubs a value the machine drew. */
@OptIn(InternalSansIoApi::class)
private class Known(
    private val text: String,
) : RandomSource {
    override fun nextInt(): Int = 0x4b455921

    override fun fill(buffer: WriteBuffer) {
        var i = 0
        while (buffer.remaining() > 0) buffer.writeByte(text[i++ % text.length].code.toByte())
    }
}

/**
 * A protocol with every input a recording must hold besides the bytes: it draws random values, acknowledges the messages the
 * app has given back, and uploads content a call gives it. The peer sends `M<n>` (a message the app must handle) and `OK`.
 */
private class FactsProtocol(
    private val flaw: Flaw = Flaw.None,
    private val header: String = "P",
) : Protocol("facts/1") {
    override val bytesEncoding: BytesEncoding get() = BytesEncoding.Plain

    override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = FactsSession(flaw, header)
}

private class FactsSession(
    private val flaw: Flaw,
    private val header: String,
) : ProtocolSession {
    lateinit var machine: FactsMachine

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine {
        val random = if (flaw == Flaw.DrawsElsewhere) Elsewhere else session.random
        val wake = if (flaw == Flaw.RingElsewhere) LaneWake { session.laneWake.wake() } else session.laneWake
        return FactsMachine(random, wake, header).also { machine = it }
    }

    override fun verdict(end: Failure): Failure = end

    override fun replay(
        call: CallParts,
        reply: Reply<Any>,
    ): Op = Put(this, Replayed(call.upload), reply)

    class Put(
        private val session: FactsSession,
        private val content: Content,
        private val reply: Reply<Any>,
    ) : Op() {
        override fun run(now: Nanos) = session.machine.upload(content, reply)

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) {
            val _ = reply.failed(end)
        }

        override fun save(into: CallBuilder) {
            val _ = into.kind("put")
        }
    }
}

private class FactsMachine(
    private val random: RandomSource,
    wake: LaneWake,
    private val header: String,
) : Machine {
    val ring = OrderedRing(8, wake)
    val messages = ArrayList<Seq>()
    private var greeted = false
    private val owed = ArrayDeque<String>()
    private var content: Content? = null
    private var headerOwed = false
    private var waiting: Reply<Any>? = null

    fun upload(
        content: Content,
        reply: Reply<Any>,
    ) {
        this.content = content
        waiting = reply
        headerOwed = true
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next {
        if (!greeted) {
            greeted = true
            val drawn = BufferFactory.managed().allocate(8.bytes)
            random.fill(drawn)
            drawn.resetForRead()
            owed += "N" + random.nextInt().toString(16) + hex(drawn) + "\n"
        }
        ring.retire { payload, how -> owed += "A$payload$how\n" }
        if (headerOwed) {
            headerOwed = false
            owed += "$header\n"
        }
        while (owed.isNotEmpty() && out.buffer().remaining() >= owed.first().length) {
            out.buffer().writeText(owed.removeFirst())
            out.cut(Mark.EndOfMessage)
        }
        if (owed.isEmpty()) {
            content?.writeTo(
                object : Sink {
                    override fun piece(piece: ByteSegments): Put = out.link(piece, Mark.None)

                    override fun finish(trailers: Fields): Put {
                        if (out.buffer().remaining() < 3) return Put.Full
                        out.buffer().writeText("\nE\n")
                        out.cut(Mark.EndOfMessage)
                        content = null
                        return Put.Taken
                    }
                },
            )
        }
        return Next.Idle
    }

    private fun hex(buffer: PlatformBuffer): String {
        val text = StringBuilder()
        while (buffer.remaining() > 0) text.append((buffer.readByte().toInt() and 0xff).toString(16))
        return text.toString()
    }

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        while (true) {
            val length = input.bytes.indexOf('\n'.code.toByte())
            if (length < 0) return Want.More
            val line = input.bytes.readText(length)
            input.bytes.readByte()
            if (line == "OK") {
                val _ = waiting?.ok("done")
            } else if (line.startsWith("M")) {
                ring.reserve(line.substring(1).toLong(), now, full = {}, reserved = { messages += it })
            }
        }
    }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) = Unit
}

/** The app of [FactsProtocol]: makes the calls, and gives messages back. */
private class FactsApp(
    private val conversation: Conversation,
    protocol: Protocol,
    sent: SentBytes = SentBytes.Checksum,
    random: RandomSource? = null,
) {
    val inner = protocol.newSession { } as FactsSession
    private val replaying = Replaying.of(conversation.recorder, conversation.transport.clock, BufferFactory.managed(), sent)
    val session = if (random == null) Session(inner, replaying) else Session(inner, replaying, random)
    val answers = ArrayList<Any>()

    fun run() = conversation.app { val _ = session.runOn(conversation.transport) }

    fun upload(
        content: Content,
        tapped: Boolean = true,
    ): Seq {
        @OptIn(InternalSansIoApi::class)
        val reply =
            object : Reply<Any> {
                var seq = Seq(-1)

                override fun ok(value: Any): Settle {
                    answers += value
                    return session.settle(seq, OpResult(0))
                }

                override fun failed(why: Failure): Settle {
                    answers += why
                    return session.settle(seq, OpResult(0))
                }
            }
        val wrapped = if (tapped) Tapped(session, content) else content
        val op = FactsSession.Put(inner, wrapped, reply)
        session.reserve(op, { error("full") }, { error("ended") }) {
            reply.seq = it
            if (wrapped is Tapped) wrapped.seq = it
        }
        val _ = session.submit(reply.seq)
        return reply.seq
    }

    fun handle(
        seq: Long,
        how: Settlement = Settlement.Done,
    ) {
        val _ = inner.machine.ring.settle(Seq(seq), how)
    }
}

private val everyByte = ByteArray(256) { it.toByte() }

class ReplayFactsTest {
    private val memory = BufferFactory.managed()

    // ── random values ────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun theValuesTheMachineDrewAreRecordedAndTheReplayDrawsTheSame() {
        val protocol = FactsProtocol()
        val played =
            protocolReplayTest(protocol) {
                val app = FactsApp(this, protocol)
                app.run()
                connect()
                peerSends("M1\n")
            }
        assertTrue(played > 1)
    }

    @Test
    fun aMachineThatDrawsFromASourceOfItsOwnIsNotReplayable() {
        val protocol = FactsProtocol(Flaw.DrawsElsewhere)
        val failure =
            assertFailsWith<AssertionError> {
                protocolReplayTest(protocol) {
                    val app = FactsApp(this, protocol)
                    app.run()
                    connect()
                    peerSends("M1\n")
                }
            }
        assertTrue("did not follow the recording" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun theRecordingHoldsEveryValueDrawnAndNeverPrintsOne() {
        val protocol = FactsProtocol()
        var draws = emptyList<RandomUsed>()
        var text = ""
        protocolReplayTest(protocol) {
            val app = FactsApp(this, protocol, random = Known("KEY!"))
            app.run()
            connect()
            peerSends("M1\n")
            draws =
                recorder
                    .recording()
                    .all
                    .map { it.fact }
                    .filterIsInstance<RandomUsed>()
            text = draws.joinToString { "$it" }
        }
        assertEquals(listOf(8, 4), draws.map { it.size }, "a fill of 8 bytes, then an int")
        assertTrue("KEY!" !in text && "bytes=8 B" in text, text)
    }

    // ── what the app gave back ───────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun theMessagesTheAppGaveBackAreRecordedAndPlayedBackInTheirOrder() {
        val protocol = FactsProtocol()
        var handled = 0
        protocolReplayTest(protocol) {
            val app = FactsApp(this, protocol)
            app.run()
            connect()
            peerSends("M5\nM6\n")
            app.handle(1)
            transport.advance(10)
            app.handle(0, Settlement.Abandoned)
            handled = recorder.recording().all.count { it.fact is MessageHandled }
        }
        assertEquals(2, handled)
    }

    @Test
    fun aRingMadeWithAWakeThatIsNotTheSessionsIsNotReplayable() {
        val protocol = FactsProtocol(Flaw.RingElsewhere)
        val failure =
            assertFailsWith<AssertionError> {
                protocolReplayTest(protocol) {
                    val app = FactsApp(this, protocol)
                    app.run()
                    connect()
                    peerSends("M5\n")
                    app.handle(0)
                }
            }
        assertTrue("did not follow the recording" in failure.message.orEmpty(), failure.message)
    }

    // ── uploads ──────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aBinaryUploadOfEveryByteValueIsRecordedPieceByPieceAndPlaysTheSame() {
        for (sent in listOf(SentBytes.Checksum, SentBytes.Keep)) {
            var pieces = 0
            val protocol = FactsProtocol()
            protocolReplayTest(protocol) {
                val app = FactsApp(this, protocol, sent)
                app.run()
                connect()
                val _ = app.upload(Pieces(listOf(everyByte.copyOfRange(0, 100), everyByte.copyOfRange(100, 256))))
                transport.advance(10)
                peerSends("OK\n")
                val kept = recorder.recording().all.map { it.fact }
                pieces = kept.count { it is UploadSent }
                assertEquals(1, kept.count { it is UploadEnded })
                assertEquals(listOf<Any>("done"), app.answers)
            }
            assertEquals(2, pieces)
        }
    }

    @Test
    fun anUploadTheAppCancelledPlaysTheSame() {
        val protocol = FactsProtocol()
        protocolReplayTest(protocol) {
            val app = FactsApp(this, protocol, SentBytes.Keep)
            app.run()
            connect()
            val seq = app.upload(Pieces(listOf(everyByte.copyOfRange(0, 100), everyByte.copyOfRange(100, 256)), cancelAfter = 1))
            transport.advance(10)
            val _ = app.session.abandon(seq)
            peerSends("OK\n")
            assertEquals(1, recorder.recording().all.count { it.fact is UploadSent })
            assertEquals(0, recorder.recording().all.count { it.fact is UploadEnded })
        }
    }

    @Test
    fun anUploadNobodyKeptCannotBePlayedBack() {
        val protocol = FactsProtocol()
        val failure =
            assertFailsWith<AssertionError> {
                protocolReplayTest(protocol) {
                    val app = FactsApp(this, protocol, SentBytes.Keep)
                    app.run()
                    connect()
                    val _ = app.upload(Pieces(listOf(everyByte)), tapped = false)
                    transport.advance(10)
                    peerSends("OK\n")
                }
            }
        assertTrue("did not follow the recording" in failure.message.orEmpty(), failure.message)
    }

    // ── the bytes we sent ────────────────────────────────────────────────────────────────────────────────────────────

    private fun talkWithPlainHeader(
        protocol: Protocol,
        sent: SentBytes,
    ): Int =
        protocolReplayTest(protocol) {
            // The recording is made by a machine that writes "P"; the protocol that plays it writes what it is built to.
            val app = FactsApp(this, FactsProtocol(header = "P"), sent)
            app.run()
            connect()
            val _ = app.upload(Pieces(listOf(everyByte)))
            transport.advance(10)
            peerSends("OK\n")
        }

    @Test
    fun keptBytesAreComparedAndTheFirstDifferentByteIsReported() {
        val failure = assertFailsWith<AssertionError> { talkWithPlainHeader(FactsProtocol(header = "Q"), SentBytes.Keep) }
        val message = failure.message.orEmpty()
        assertTrue("recorded byte 0x50 at byte" in message && "played byte 0x51 at byte" in message, message)
    }

    @Test
    fun aChecksumSaysThatTheBytesDifferButNotWhere() {
        val failure = assertFailsWith<AssertionError> { talkWithPlainHeader(FactsProtocol(header = "Q"), SentBytes.Checksum) }
        val message = failure.message.orEmpty()
        assertTrue("did not follow the recording" in message && "at byte" !in message, message)
    }

    // ── the file ─────────────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun everyFactIsInTheFileAndReadsBackEqual() {
        val protocol = FactsProtocol()
        var file: PlatformBuffer? = null
        protocolReplayTest(protocol) {
            val app = FactsApp(this, protocol, SentBytes.Keep)
            app.run()
            connect()
            peerSends("M1\n")
            val _ = app.upload(Pieces(listOf(everyByte)))
            transport.advance(10)
            app.handle(0)
            peerSends("OK\n")
            file = recorder.recording().encode(memory, protocol.name, RealBytesOnCi.Allow)
        }
        val read = assertIs<ReadBack.Replayable>(RecordingFile.read(file!!, memory))
        val kinds =
            read.recorder
                .recording()
                .all
                .map { it.fact::class.simpleName }
                .toSet()
        for (kind in listOf("UploadSent", "UploadEnded", "MessageHandled", "RandomUsed", "BytesSent")) assertTrue(kind in kinds, "$kinds")
        replayTest(recordingOf(file!!), protocol) { it.assertSameAsRecorded() }
        read.release()
        file!!.freeNativeMemory()
    }

    // ── scrubbing ────────────────────────────────────────────────────────────────────────────────────────────────────

    private fun recordedFile(
        sent: SentBytes,
        draws: RandomSource?,
        upload: ByteArray,
    ): PlatformBuffer {
        val protocol = FactsProtocol()
        val conversation = Conversation(Int.MAX_VALUE)
        val app = FactsApp(conversation, protocol, sent, draws)
        app.run()
        conversation.connect()
        val _ = app.upload(Pieces(listOf(upload)))
        conversation.transport.advance(10)
        conversation.peerSends("OK\n")
        return conversation.recorder.recording().encode(memory, protocol.name, RealBytesOnCi.Allow)
    }

    private fun scrubOf(
        file: PlatformBuffer,
        secret: String,
        contents: ScrubContents = ScrubContents.Keep,
    ): com.ditchoom.sansio.testkit.Scrubbed<String> {
        val read = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))
        return scrubbed(read, FactsProtocol(), Secrets.of(secret), contents, memory) { Verdict.Fails("always") }
    }

    private fun ReadBackFile.contains(text: String): Boolean {
        for (i in 0..buffer.limit() - text.length) {
            var same = true
            for (j in text.indices) {
                if (buffer[i + j] != text[j].code.toByte()) {
                    same = false
                    break
                }
            }
            if (same) return true
        }
        return false
    }

    private class ReadBackFile(
        val buffer: PlatformBuffer,
    )

    @Test
    fun aSecretInAnUploadIsFoundAndOverwritten() {
        val file = recordedFile(SentBytes.Checksum, null, "AAAA-s3cr3t-token-BBBB".encodeToByteArray())
        assertTrue(ReadBackFile(file).contains("s3cr3t-token"))
        val done = assertIs<Scrubbed.Done<String>>(scrubOf(file, "s3cr3t-token"))
        val out = done.recording.encode(memory)
        assertTrue(!ReadBackFile(out).contains("s3cr3t-token") && ReadBackFile(out).contains("AAAA-xxxxxxxxxxxx-BBBB"))
        assertEquals("s3cr3t-token".length.toLong(), done.overwritten.inWholeBytes)
        replayTest(recordingOf(out), FactsProtocol()) { it.assertSameAsRecorded() }
    }

    @Test
    fun theContentsOfAnUploadAreOverwrittenWhenAsked() {
        val file = recordedFile(SentBytes.Checksum, null, "AAAA-plain-body-BBBB".encodeToByteArray())
        val done = assertIs<Scrubbed.Done<String>>(scrubOf(file, "AAAA", ScrubContents.Overwrite(FactsProtocol())))
        val out = done.recording.encode(memory)
        assertTrue(!ReadBackFile(out).contains("plain-body") && !ReadBackFile(out).contains("AAAA"))
    }

    @Test
    fun aSecretTheMachineDrewIsFoundAndOverwritten() {
        val file = recordedFile(SentBytes.Checksum, Known("KEYBYTES"), "body".encodeToByteArray())
        assertTrue(ReadBackFile(file).contains("KEYBYTES"))
        val done = assertIs<Scrubbed.Done<String>>(scrubOf(file, "KEYBYTES"))
        val out = done.recording.encode(memory)
        assertTrue(!ReadBackFile(out).contains("KEYBYTES"))
        replayTest(recordingOf(out), FactsProtocol()) { it.assertSameAsRecorded() }
    }

    @Test
    fun aSecretInTheBytesTheMachineWroteAndKeptIsNamedNotOverwritten() {
        // The machine writes the header from its own settings: a file that says otherwise would not follow what it writes.
        val protocol = FactsProtocol(header = "s3cr3t-header")
        val conversation = Conversation(Int.MAX_VALUE)
        val app = FactsApp(conversation, protocol, SentBytes.Keep)
        app.run()
        conversation.connect()
        val _ = app.upload(Pieces(listOf("body".encodeToByteArray())))
        conversation.transport.advance(10)
        conversation.peerSends("OK\n")
        val file = conversation.recorder.recording().encode(memory, protocol.name, RealBytesOnCi.Allow)
        val read = assertIs<ReadBack.Replayable>(RecordingFile.read(file, memory))
        val answer = scrubbed(read, protocol, Secrets.of("s3cr3t-header"), ScrubContents.Keep, memory) { Verdict.Fails("always") }
        val couldNot = assertIs<Scrubbed.CouldNotCheck>(answer, "$answer")
        assertTrue(couldNot.places.any { it is NotSearched.SentSecretKept }, "${couldNot.places}")
    }

    @Test
    fun aFileOfAnOlderVersionIsNamedNotGuessed() {
        val file = recordedFile(SentBytes.Keep, null, everyByte)
        val older = memory.allocate(file.limit().bytes)
        for (i in 0 until file.limit()) {
            older.writeByte(
                if (i ==
                    "socket-recording v".length
                ) {
                    '2'.code.toByte()
                } else if (i == "socket-recording v".length + 1) {
                    ' '.code.toByte()
                } else {
                    file[i]
                },
            )
        }
        older.resetForRead()
        val failure = assertIs<ReadBack.Unreadable>(RecordingFile.read(older, memory)).failure
        assertEquals("2", assertIs<com.ditchoom.sansio.ReadFailure.UnknownVersion>(failure).found)
        assertTrue(failure.toString().contains("reads v${RecordingFile.OLDEST} to v${RecordingFile.VERSION}"))
    }
}
