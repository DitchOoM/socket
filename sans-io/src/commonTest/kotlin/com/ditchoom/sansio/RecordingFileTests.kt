@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(RecordsRealBytes::class, com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.openSegmentCount
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.buffer.writeText
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.replaycheck.Tape
import com.ditchoom.sansio.replaycheck.TapeClock
import com.ditchoom.sansio.replaycheck.startOn
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ProtocolAuthor::class)
private object NoRoute : Failure {
    override val kind: FailureKind get() = FailureKind.noConnection

    override fun toString(): String = "Failure/NoRoute"
}

/**
 * The `v4` recording file: what is written is what is read back, fact for fact; a file that is cut, damaged, of another
 * version or of lying sizes is refused with a typed reason and makes nothing it cannot give back.
 */
class RecordingFileTests {
    private val memory = FileTestMemory()
    private val segments = openSegmentCount()
    private val clock = TapeClock()
    private val recorder = Recorder(1.MiB, WhenFull.Stop)
    private val tape = Tape(clock, Replaying.of(recorder, clock, memory))

    private fun text(s: String): ReadBuffer = s.toReadBuffer()

    /** Two links of one session with a refused dial between: bytes, calls, a cancel, a kept slice and its release, a close. */
    private fun scenario() {
        val reconnect = Reconnect.with(ReconnectDecide { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 50)) })
        val echo = Echo(reconnect)
        val run = echo.session.startOn(tape)
        tape.refuse(NoRoute)
        clock.advanceTo(Nanos(50))
        val link = tape.dial()
        link.open()
        val _ = link.flush(64)
        clock.advanceTo(Nanos(60))
        val _ = link.offer(text("abcdefg"), Mark.None)
        val _ = link.flush(64)
        clock.advanceTo(Nanos(70))
        val _ = link.offer(text("h"), Mark.EndOfMessage)
        val _ = echo.say("hello")
        val _ = link.flush(64)
        val doomed = echo.say("never settled")
        assertEquals(Settle.Settled, echo.session.abandon(doomed))
        clock.advanceTo(Nanos(80))
        val _ = link.offer(text("KEEP"), Mark.None)
        val _ = link.flush(64)
        link.release(0, 4)
        val _ = link.flush(64)
        link.end(End.PeerReset(com.ditchoom.outcome.RawCode(7)))
        link.answer(End.PeerReset(com.ditchoom.outcome.RawCode(7)))
        clock.advanceTo(Nanos(200))
        val again = tape.dial()
        again.open()
        val _ = again.flush(7)
        echo.session.close(1.seconds, EndCode.None)
        val _ = again.flush(64)
        val lost = End.Lost(LossKind.Other, LossCause.Failed(NoRoute))
        again.end(lost)
        again.answer(lost)
        assertTrue(run.isOver)
    }

    private fun saved(machine: String = "echo/1"): PlatformBuffer = recorder.recording().encode(memory, machine, RealBytesOnCi.Allow)

    private fun readBack(file: ReadBuffer): ReadBack = RecordingFile.read(file, memory)

    private fun Recorded<Observed>.sameAs(other: Recorded<Observed>): Boolean = at == other.at && "$fact" == "${other.fact}"

    @Test
    fun whatIsWrittenIsWhatIsReadBack_everyFactItsTimeAndItsBytes() {
        scenario()
        val file = saved()
        val read = readBack(file)
        assertIs<ReadBack.Replayable>(read)
        assertEquals(listOf("echo/1"), read.connections.protocols())
        assertEquals(Began.Unknown, read.began)
        assertEquals(RecordingLabel.RealBytes, read.label)
        val was = recorder.recording().all.filter { it.fact is ReplayFact }
        val now = read.recorder.recording().all
        assertEquals(was.size, now.size)
        for (k in was.indices) assertTrue(was[k].sameAs(now[k]), "fact $k: ${was[k]} vs ${now[k]}")
        assertEquals(Handed.Whole, read.recorder.recording().handed)
        assertEquals(recorder.used.inWholeBytes, read.recorder.used.inWholeBytes, "the same budget is spent")
        // The bytes themselves, not only what is printed of them.
        val arrived = was.map { it.fact }.filterIsInstance<Arrived>().zip(now.map { it.fact }.filterIsInstance<Arrived>())
        assertTrue(arrived.isNotEmpty())
        for ((a, b) in arrived) assertEquals(bytesOf(a), bytesOf(b))
        val calls = was.map { it.fact }.filterIsInstance<Submitted>().zip(now.map { it.fact }.filterIsInstance<Submitted>())
        assertEquals(2, calls.size)
        for ((a, b) in calls) {
            assertEquals(a.call.kind, b.call.kind)
            assertEquals(a.call.textOf(0), b.call.textOf(0))
        }
        // The failures are kept as what they were, or as what they printed.
        val ends = was.map { it.fact }.filterIsInstance<DialAnswered>().zip(now.map { it.fact }.filterIsInstance<DialAnswered>())
        for ((a, b) in ends) assertEquals("${a.end}", "${b.end}")
        assertTrue(now.map { it.fact }.filterIsInstance<DialAnswered>().any { it.end.kind is FailureKind.NoConnection })
        assertTrue(now.map { it.fact }.filterIsInstance<LinkEnded>().any { it.end is End.PeerReset })
        val lost =
            now
                .map { it.fact }
                .filterIsInstance<LinkEnded>()
                .map { it.end }
                .filterIsInstance<End.Lost>()
                .single()
        assertEquals("$NoRoute", "${assertIs<LossCause.Failed>(lost.cause).failure}")
        read.release()
        file.freeNativeMemory()
        recorder.release()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount(), "every copy is given back")
    }

    private fun bytesOf(a: Arrived): String {
        val out = BufferFactory.managed().allocate(maxOf(a.size, 1).bytes)
        a.writeTo(out)
        out.resetForRead()
        return out.readText(out.remaining())
    }

    @Test
    fun theFirstLineSaysWhatTheFileHoldsAndWhoMadeIt() {
        scenario()
        val file = saved()
        val first =
            file
                .readText(minOf(file.remaining(), 150))
                .lineSequence()
                .take(5)
                .toList()
        assertEquals("socket-recording v11 REAL-BYTES do not share", first[0])
        assertEquals("began unknown", first[1])
        assertEquals("connections 1", first[2])
        assertEquals("connection echo/1 unknown", first[3])
        file.freeNativeMemory()
        recorder.release()
        memory.assertNoneLive()
    }

    @Test
    fun noRealBytesAreInAFileOfFacts_andItReadsBackAsLinesToRead() {
        scenario()
        val facts = recorder.recording().encodeFacts(memory)
        val whole = facts.readText(facts.remaining())
        assertTrue(whole.startsWith("socket-recording v11 FACTS\n"))
        for (secret in listOf("abcdefg", "hello", "never settled", "KEEP")) assertFalse(secret in whole, "a file of facts held '$secret'")
        val copy = copyOf(facts, memory) { _, b -> b }
        val read = readBack(copy)
        assertIs<ReadBack.ForReading>(read)
        assertEquals(recorder.recording().all.size, read.lines.size)
        assertTrue(read.lines.first().contains("ns"), read.lines.first())
        for (cut in 0 until copy.limit()) {
            val shorter = copyOf(copy, memory, length = cut) { _, b -> b }
            val answer = readBack(shorter)
            assertIs<ReadBack.Unreadable>(answer, "a facts file of $cut bytes was read")
            shorter.freeNativeMemory()
        }
        copy.freeNativeMemory()
        facts.freeNativeMemory()
        recorder.release()
        memory.assertNoneLive()
    }

    @Test
    fun everyCutIsRefused_aCutFileNeverLoadsAsAShorterRecording() {
        scenario()
        val file = saved()
        val size = file.limit()
        for (length in 0 until size) {
            val cut = copyOf(file, memory, length = length) { _, b -> b }
            val answer = readBack(cut)
            val unreadable = assertIs<ReadBack.Unreadable>(answer, "a file cut at $length of $size bytes was read")
            assertTrue(
                unreadable.failure is ReadFailure.CutShort || unreadable.failure is ReadFailure.NotARecording,
                "$length: ${unreadable.failure}",
            )
            cut.freeNativeMemory()
        }
        file.freeNativeMemory()
        recorder.release()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }

    @Test
    fun everyDamagedBitIsRefused() {
        scenario()
        val file = saved()
        val size = file.limit()
        for (index in 0 until size) {
            for (bit in 0 until 8) {
                val damaged = copyOf(file, memory) { i, b -> if (i == index) (b.toInt() xor (1 shl bit)).toByte() else b }
                val answer = readBack(damaged)
                assertIs<ReadBack.Unreadable>(answer, "bit $bit of byte $index of $size was changed and the file was read")
                damaged.freeNativeMemory()
            }
        }
        file.freeNativeMemory()
        recorder.release()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }

    @Test
    fun anotherVersionIsNamedNotGuessed() {
        scenario()
        val file = saved()
        val future =
            copyOf(file, memory) { i, b ->
                if (i ==
                    "socket-recording v".length
                ) {
                    'x'.code.toByte()
                } else if (i == "socket-recording v".length + 1) {
                    ' '.code.toByte()
                } else {
                    b
                }
            }
        val answer = assertIs<ReadBack.Unreadable>(readBack(future))
        val failure = assertIs<ReadFailure.UnknownVersion>(answer.failure)
        assertEquals("x", failure.found)
        // A file of the version before this one is named too, never read as this version's (v4 had no provenance lines).
        val v4 =
            copyOf(file, memory) { i, b ->
                if (i ==
                    "socket-recording v".length
                ) {
                    '4'.code.toByte()
                } else if (i == "socket-recording v".length + 1) {
                    ' '.code.toByte()
                } else {
                    b
                }
            }
        assertEquals("4", assertIs<ReadFailure.UnknownVersion>(assertIs<ReadBack.Unreadable>(readBack(v4)).failure).found)
        v4.freeNativeMemory()
        val older =
            copyOf(file, memory) { i, b ->
                if (i ==
                    "socket-recording v".length
                ) {
                    '3'.code.toByte()
                } else if (i == "socket-recording v".length + 1) {
                    ' '.code.toByte()
                } else {
                    b
                }
            }
        assertEquals("3", assertIs<ReadFailure.UnknownVersion>(assertIs<ReadBack.Unreadable>(readBack(older)).failure).found)
        older.freeNativeMemory()
        val notOne = readBack("hello, this is not a recording at all\n".toReadBuffer())
        assertEquals(ReadFailure.NotARecording, assertIs<ReadBack.Unreadable>(notOne).failure)
        assertEquals(ReadFailure.CutShort, assertIs<ReadBack.Unreadable>(readBack("".toReadBuffer())).failure)
        future.freeNativeMemory()
        file.freeNativeMemory()
        recorder.release()
        memory.assertNoneLive()
    }

    @Test
    fun aRecordingThatWasCutIsWrittenAsCutAndReadAsCut() {
        val small = Recorder((12 * Recorder.ENTRY_BYTES).bytes, WhenFull.Stop)
        val cutTape = Tape(clock, Replaying.of(small, clock, memory))
        val echo = Echo()
        val run = echo.session.startOn(cutTape)
        val link = cutTape.dial()
        link.open()
        for (round in 1..30) {
            clock.advanceTo(Nanos(round * 10L))
            val _ = link.offer(text("wxyz"), Mark.None)
            val _ = link.flush(64)
        }
        link.end(End.PeerFinished)
        link.answer(End.PeerFinished)
        assertTrue(run.isOver)
        assertIs<Handed.CutAt>(small.recording().handed)
        val file = small.recording().encode(memory, "echo/1", RealBytesOnCi.Allow)
        val read = assertIs<ReadBack.Replayable>(readBack(file))
        val cut = assertIs<Handed.CutAt>(read.recorder.recording().handed)
        val first =
            small
                .recording()
                .all
                .first { it.fact is ReplayFact }
                .at.raw
        assertEquals((small.recording().handed as Handed.CutAt).time.raw - first, cut.time.raw)
        assertEquals("BudgetSpent", "${cut.why}")
        read.release()
        file.freeNativeMemory()
        small.release()
        recorder.release()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount())
    }

    @Test
    fun aProtocolNameIsOneShortWord() {
        scenario()
        for (bad in listOf("", "two\nlines", "two words", "a".repeat(RecordedConnection.MAX_PROTOCOL + 1))) {
            assertFailsWith<ConnectionInvalid> { recorder.recording().encode(memory, bad, RealBytesOnCi.Allow) }
        }
        recorder.release()
        memory.assertNoneLive()
    }

    @Test
    fun realBytesAreNotWrittenOnCiUnlessAskedByName() {
        scenario()
        assertFailsWith<RealBytesRefusedOnCi> { recorder.recording().encode(memory, "echo/1", where = RunsWhere.Ci) }
        recorder.recording().encode(memory, "echo/1", where = RunsWhere.Local).freeNativeMemory()
        recorder.recording().encode(memory, "echo/1", RealBytesOnCi.Allow, RunsWhere.Ci).freeNativeMemory()
        recorder.recording().encode(memory, "echo/1", RealBytesOnCi.Allow).freeNativeMemory()
        assertTrue(ciValueMeansCi("true") && ciValueMeansCi("1") && ciValueMeansCi("yes"))
        assertFalse(ciValueMeansCi("") || ciValueMeansCi("false") || ciValueMeansCi("0"))
        recorder.release()
        memory.assertNoneLive()
    }

    @Test
    fun aFileThatLiesAboutItsSizesIsRefusedBeforeAnythingIsMadeForThem() {
        // A body whose checksum is right and whose single fact claims 2 GiB of peer bytes in a 20-byte file, a million facts in a
        // header over no body, and more sessions than facts.
        val body = byteArrayOf(0, 2, 0, 1, 's'.code.toByte(), 0, 0, 0, 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0xff.toByte(), 0x07)
        val huge = fileOf("facts 1 bytes 2147483647", "cut none", body)
        assertIs<ReadBack.Unreadable>(readBack(huge))
        huge.freeNativeMemory()
        val sizeLie = fileOf("facts 1 bytes 0", "cut none", body)
        assertIs<ReadBack.Unreadable>(readBack(sizeLie))
        sizeLie.freeNativeMemory()
        val many = fileOf("facts 1000000 bytes 0", "cut none", body)
        assertIs<ReadBack.Unreadable>(readBack(many))
        many.freeNativeMemory()
        val limited = fileOf("facts 5 bytes 0", "cut none", body)
        val answer = RecordingFile.read(limited, memory, ReadLimits(maxFacts = 4, maxLines = 4))
        assertIs<ReadFailure.TooLarge>(assertIs<ReadBack.Unreadable>(answer).failure)
        limited.freeNativeMemory()
        assertEquals(0, memory.live, "nothing was made for a size that was never there")
    }

    @Test
    fun aFuzzedFileWithAMendedChecksumIsReadOrRefusedButNeverCrashesAndGivesEverythingBack() {
        scenario()
        val file = saved()
        val size = file.limit()
        val random = Random(20261216)
        var read = 0
        var refused = 0
        repeat(4_000) {
            val flips = 1 + random.nextInt(3)
            val at = IntArray(flips) { random.nextInt(size - 12) }
            val value = IntArray(flips) { random.nextInt(256) }
            val mutated =
                copyOf(file, memory, mend = true) { i, b ->
                    val k = at.indexOf(i)
                    if (k >= 0) value[k].toByte() else b
                }
            when (val answer = readBack(mutated)) {
                is ReadBack.Replayable -> {
                    read++
                    answer.release()
                }
                is ReadBack.ForReading -> Unit
                is ReadBack.Unreadable -> refused++
            }
            mutated.freeNativeMemory()
        }
        assertTrue(refused > 0 && read > 0, "the fuzz reached both outcomes: $read read, $refused refused")
        file.freeNativeMemory()
        recorder.release()
        memory.assertNoneLive()
        assertEquals(segments, openSegmentCount(), "what a half-read file made was given back")
    }

    @Test
    fun randomBytesAreNeverARecording() {
        val random = Random(7)
        repeat(500) {
            val length = random.nextInt(400)
            val junk = memory.allocate(maxOf(length, 1).bytes)
            repeat(length) { junk.writeByte(random.nextInt(256).toByte()) }
            junk.resetForRead()
            assertIs<ReadBack.Unreadable>(readBack(junk))
            junk.freeNativeMemory()
        }
        memory.assertNoneLive()
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────────────────────

    /** A copy of [from] (or its first [length] bytes) with each byte passed through [change]; its checksum made right again when [mend]. */
    private fun copyOf(
        from: ReadBuffer,
        memory: BufferFactory,
        length: Int = from.limit(),
        mend: Boolean = false,
        change: (Int, Byte) -> Byte,
    ): PlatformBuffer {
        val out = memory.allocate(maxOf(length, 1).bytes)
        for (i in 0 until length) out.writeByte(change(i, from[i]))
        if (mend && length > 12) {
            var hash = RecordingWriter.FNV_BASIS
            for (i in 0 until length - 12) hash = RecordingWriter.fold(hash, out[i].toInt())
            for (i in 0 until 8) out[length - 12 + i] = ((hash ushr (8 * i)) and 0xff).toByte()
        }
        out.resetForRead()
        return out
    }

    /** A file with the given counts and cut lines, [body] as its facts, and a right checksum and end mark. */
    private fun fileOf(
        counts: String,
        cut: String,
        body: ByteArray,
    ): PlatformBuffer {
        val head =
            "socket-recording v5 REAL-BYTES do not share\nbegan unknown\nconnections 1\nconnection echo/1 unknown\n" +
                "$counts\n$cut\n---\n"
        val out = memory.allocate((head.length + body.size + 12).bytes)
        out.writeText(head)
        var hash = RecordingWriter.FNV_BASIS
        for (b in body) out.writeByte(b)
        for (i in 0 until out.position()) hash = RecordingWriter.fold(hash, out[i].toInt())
        for (i in 0 until 8) out.writeByte(((hash ushr (8 * i)) and 0xff).toByte())
        out.writeText("END\n")
        out.resetForRead()
        return out
    }
}
