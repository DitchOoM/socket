package com.ditchoom.http.h3

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.h3.reference.Digest
import com.ditchoom.http.h3.reference.EncoderStep
import com.ditchoom.http.h3.reference.EncoderTraffic
import com.ditchoom.http.h3.reference.QpackTraffic
import com.ditchoom.http.h3.reference.ReferenceBlockedSection
import com.ditchoom.http.h3.reference.ReferenceDecoderStreamWrite
import com.ditchoom.http.h3.reference.ReferenceQpackDecoder
import com.ditchoom.http.h3.reference.ReferenceQpackDecoderStream
import com.ditchoom.http.h3.reference.ReferenceQpackEncoder
import com.ditchoom.http.h3.reference.RfcChanges
import com.ditchoom.http.h3.reference.bytes
import com.ditchoom.testshared.FixtureBuffers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [QpackEncoder] and [QpackDecoder] against the QPACK they were made from, which waited and locked with coroutines
 * (package `reference`): the same bytes for the same calls, and the same sections and instructions taken and refused.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QpackReferenceTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val pool = BufferPool(threadingMode = ThreadingMode.SingleThreaded, factory = FixtureBuffers)

    private fun bytesOf(instruction: QpackEncoderInstruction): List<Byte> {
        val buffer = FixtureBuffers.allocate((64 * 1024).bytes)
        QpackEncoderInstructionCodec.encode(buffer, instruction)
        buffer.resetForRead()
        return buffer.taken()
    }

    /** The bytes of a buffer this test owns, which it frees: wasm's linear memory is not garbage collected. */
    private fun ReadBuffer.taken(): List<Byte> = bytes().also { freeIfNeeded() }

    private fun refusal(block: () -> Unit): String =
        try {
            block()
            "taken"
        } catch (e: Exception) {
            described(e)
        }

    private fun described(e: Throwable): String {
        val violation = (e as? Http3StreamException)?.violation ?: return "${e::class.simpleName}: ${e.message}"
        val cause = (violation as? Http3Violation.Qpack.QpackDecompressionFailed)?.cause ?: return violation.toString()
        return "QpackDecompressionFailed(${cause::class.simpleName}: ${cause.message})"
    }

    // --- the encoder -------------------------------------------------------------------------------------------------

    @Test
    fun theEncoderSendsTheBytesTheReferenceSends() =
        runTest {
            val met = mutableMapOf<String, Int>()
            val digest = Digest()
            RfcChanges.reset()

            fun met(what: String) {
                met[what] = (met[what] ?: 0) + 1
            }
            for (seed in 0 until EncoderTraffic.SEEDS) {
                val traffic = EncoderTraffic(seed)
                val sentByReference = mutableListOf<List<Byte>>()
                val reference =
                    ReferenceQpackEncoder(traffic.maxCapacity, traffic.maxBlocked) {
                        sentByReference += bytesOf(it)
                        met(it::class.simpleName!!)
                    }
                val encoder = QpackEncoder(traffic.maxCapacity.bytes, traffic.maxBlocked)
                repeat(EncoderTraffic.STEPS) { i ->
                    val where = "seed $seed, step $i"
                    when (val step = traffic.step(i)) {
                        is EncoderStep.Capacity -> {
                            reference.setCapacity(step.capacity)
                            encoder.setCapacity(step.capacity.bytes)
                        }
                        is EncoderStep.Encode -> {
                            val expected = reference.encodeSection(step.fields, step.streamId, pool).taken()
                            val section = encoder.encodeSection(step.fields, step.streamId, pool)
                            assertEquals(expected, section.payload.taken(), where)
                            digest.add(expected)
                            if (expected[0] != 0.toByte()) {
                                met("section with references")
                                traffic.referenced(step.streamId)
                            }
                        }
                        is EncoderStep.Receive -> {
                            val expected =
                                try {
                                    reference.processDecoderInstruction(step.instruction)
                                    "taken"
                                } catch (e: Exception) {
                                    described(e)
                                }
                            assertEquals(expected, refusal { encoder.receive(step.instruction) }, where)
                            // The traffic goes on with a stream it cancelled, as if it were a new one; no stream is used twice on a connection.
                            val instruction = step.instruction
                            if (instruction is QpackDecoderInstruction.StreamCancellation) encoder.streamOver(instruction.streamId)
                            met("${step.instruction::class.simpleName} ${if (expected == "taken") "taken" else "refused"}")
                        }
                    }
                    val sent = mutableListOf<List<Byte>>()
                    encoder.sendInstructions { sent += bytesOf(it) }
                    assertEquals(sentByReference, sent, where)
                    sent.forEach(digest::add)
                    sentByReference.clear()
                    if (reference.insertCountValue.value * 32 > traffic.maxCapacity) met("table that evicted")
                    assertEquals(reference.insertCountValue, encoder.insertCount, where)
                    assertEquals(reference.outstandingStreams(), encoder.outstandingStreams, where)
                }
            }
            for (what in ENCODER_MEETS) assertTrue((met[what] ?: 0) >= 10, "$what: met ${met[what]} times in $met")
            // Where RFC 9204 §2.1.1 changed the answer, each way it can: the reference holds to the RFC there, and these are how often.
            assertTrue(RfcChanges.insertBecameLiteral > 10, "inserts that were literals: ${RfcChanges.insertBecameLiteral}")
            assertTrue(RfcChanges.duplicateNotMade > 0, "duplicates not made: ${RfcChanges.duplicateNotMade}")
            assertTrue(RfcChanges.capacityNotLowered > 10, "capacities not lowered: ${RfcChanges.capacityNotLowered}")
            assertEquals(BYTES_AT_THE_SPLIT, digest.hex, "the bytes of 417f5cb97 but for RFC 9204 §2.1.1 (see RfcChanges)")
        }

    // --- the decoder -------------------------------------------------------------------------------------------------

    /** The reference decoder, its blocked sections waiting in [scope]. */
    private inner class Reference(
        private val scope: TestScope,
        capacity: Long,
        limit: Long,
        maxBlocked: Long,
    ) {
        val told = mutableListOf<QpackDecoderInstruction>()
        val ended = mutableMapOf<Http3StreamId, String>()
        private val streams = mutableMapOf<Http3StreamId, CompletableDeferred<Throwable>>()
        private val jobs = Job()
        private val decoder =
            ReferenceQpackDecoder(
                capacity,
                object : ReferenceQpackDecoderStream() {
                    override suspend fun write(instruction: QpackDecoderInstruction): ReferenceDecoderStreamWrite {
                        told += instruction
                        return ReferenceDecoderStreamWrite.Sent
                    }
                },
                limit,
                maxBlocked,
            ) { awaitCancellation() }

        val blocked: Int get() = decoder.blockedStreamCount

        fun section(
            streamId: Http3StreamId,
            section: ReadBuffer,
        ) {
            val abandoned = CompletableDeferred<Throwable>().also { streams[streamId] = it }
            val stream =
                object : ReferenceBlockedSection {
                    override fun detach(section: ReadBuffer) = section

                    override suspend fun awaitAbandoned(): Throwable = abandoned.await()
                }
            scope.launch(jobs) {
                ended[streamId] =
                    try {
                        decoder.decodeSection(section, streamId, null, stream).toString()
                    } catch (e: Exception) {
                        described(e)
                    }
            }
            scope.runCurrent()
        }

        suspend fun receive(instruction: QpackEncoderInstruction): String {
            val answer =
                try {
                    decoder.applyEncoderInstruction(instruction)
                    "taken"
                } catch (e: Exception) {
                    described(e)
                }
            scope.runCurrent()
            return answer
        }

        fun abandon(
            streamId: Http3StreamId,
            why: Throwable,
        ) {
            streams.getValue(streamId).complete(why)
            scope.runCurrent()
        }

        fun end() {
            jobs.cancelChildren()
            scope.runCurrent()
        }
    }

    /** [QpackDecoder] and [QpackAcknowledgments], driven with no coroutine. */
    private inner class Driven(
        capacity: Long,
        limit: Long,
        maxBlocked: Long,
    ) {
        val told = mutableListOf<QpackDecoderInstruction>()
        val ended = mutableMapOf<Http3StreamId, String>()
        val waiting = LinkedHashMap<Http3StreamId, Pair<QpackSectionRead.Blocked, ReadBuffer>>()
        private val decoder = QpackDecoder(capacity, limit, maxBlocked)
        private val acknowledgments = QpackAcknowledgments()

        val blocked: Int get() = decoder.blockedStreams

        fun section(
            streamId: Http3StreamId,
            section: ReadBuffer,
        ) = ending(streamId) {
            when (val read = decoder.read(section, null)) {
                is QpackSectionRead.Blocked -> waiting[streamId] = read to section
                is QpackSectionRead.Read -> finish(streamId, read)
            }
        }

        fun receive(instruction: QpackEncoderInstruction): String {
            val answer = refusal { decoder.receive(instruction) }
            if (answer != "taken") return answer
            acknowledgments.incrementTo(decoder.insertCount)?.let {
                told += it
                acknowledgments.sent(decoder.insertCount)
            }
            for ((streamId, wait) in waiting.toList()) {
                val (blocked, section) = wait
                if (blocked.requiredInsertCount > decoder.insertCount) continue
                waiting.remove(streamId)
                decoder.unblocked()
                ending(streamId) { finish(streamId, decoder.resume(blocked, section, null)) }
            }
            return answer
        }

        fun abandon(
            streamId: Http3StreamId,
            why: Throwable,
        ) {
            waiting.remove(streamId)
            decoder.unblocked()
            told += QpackDecoderInstruction.StreamCancellation(streamId)
            ended[streamId] = described(why)
        }

        private fun finish(
            streamId: Http3StreamId,
            read: QpackSectionRead.Read,
        ) {
            val references = read.requiredInsertCount > InsertCount.ZERO
            when (read) {
                is QpackSectionRead.Fields -> {
                    if (references) {
                        told += QpackDecoderInstruction.SectionAck(streamId)
                        acknowledgments.sent(read.requiredInsertCount)
                    }
                    ended[streamId] = read.fields.toString()
                }
                is QpackSectionRead.TooLarge -> {
                    if (references) told += QpackDecoderInstruction.StreamCancellation(streamId)
                    throw Http3StreamException(read.violation)
                }
            }
        }

        private fun ending(
            streamId: Http3StreamId,
            block: () -> Unit,
        ) {
            try {
                block()
            } catch (e: Exception) {
                ended[streamId] = described(e)
            }
        }
    }

    private fun bufferOf(bytes: List<Byte>): PlatformBuffer {
        val buffer = FixtureBuffers.allocate((bytes.size.coerceAtLeast(1)).bytes)
        for (b in bytes) buffer.writeByte(b)
        buffer.resetForRead()
        return buffer
    }

    @Test
    fun theDecoderTakesAndRefusesWhatTheReferenceDoes() =
        runTest {
            val met = mutableMapOf<String, Int>()
            RfcChanges.reset()

            fun met(what: String) {
                met[what] = (met[what] ?: 0) + 1
            }
            for (seed in 0 until DECODER_SEEDS) {
                val traffic = QpackTraffic(seed)
                val random = traffic.random
                val capacity = longArrayOf(0, 128, 256, 4096)[random.nextInt(4)]
                val limit = longArrayOf(200, 1000, 64 * 1024)[random.nextInt(3)]
                val maxBlocked = longArrayOf(0, 1, 100)[random.nextInt(3)]
                val peer = QpackEncoder(capacity.bytes, 100)
                val reference = Reference(this, capacity, limit, maxBlocked)
                val driven = Driven(capacity, limit, maxBlocked)
                val encoderStream = ArrayDeque<QpackEncoderInstruction>()
                peer.setCapacity(capacity.bytes)
                peer.sendInstructions { encoderStream += it }
                repeat(DECODER_STEPS) { i ->
                    val where = "seed $seed, step $i"
                    val streamId = Http3StreamId(4L * i)
                    when (random.nextInt(10)) {
                        // A section the peer encoded, sometimes with a bit flipped; its inserts come when they come.
                        in 0..3 -> {
                            val section =
                                peer
                                    .encodeSection(traffic.fields(), streamId, pool)
                                    .payload
                                    .taken()
                                    .toMutableList()
                            peer.sendInstructions { encoderStream += it }
                            if (random.nextInt(4) == 0) {
                                val at = random.nextInt(section.size)
                                section[at] = (section[at].toInt() xor (1 shl random.nextInt(8))).toByte()
                                met("flipped section")
                            }
                            reference.section(streamId, bufferOf(section))
                            driven.section(streamId, bufferOf(section))
                        }
                        // A section of any bytes.
                        4 -> {
                            val section = List(random.nextInt(0, 24)) { random.nextInt().toByte() }
                            reference.section(streamId, bufferOf(section))
                            driven.section(streamId, bufferOf(section))
                        }
                        in 5..7 ->
                            repeat(1 + random.nextInt(3)) {
                                val instruction = encoderStream.removeFirstOrNull()
                                if (instruction != null) assertEquals(reference.receive(instruction), driven.receive(instruction), where)
                            }
                        // An instruction the peer's encoder would not send.
                        8 -> {
                            val instruction =
                                when (random.nextInt(4)) {
                                    0 -> QpackEncoderInstruction.Duplicate(random.nextLong(0, 6))
                                    1 -> QpackEncoderInstruction.InsertWithNameRef(random.nextLong(0, 120), random.nextBoolean(), "v")
                                    2 -> QpackEncoderInstruction.SetCapacity(random.nextLong(0, capacity + 32))
                                    else -> QpackEncoderInstruction.InsertWithLiteralName("x", "v".repeat(random.nextInt(200)))
                                }
                            val answer = reference.receive(instruction)
                            assertEquals(answer, driven.receive(instruction), where)
                            met(if (answer == "taken") "instruction taken" else "instruction refused")
                        }
                        else ->
                            driven.waiting.keys.firstOrNull()?.let {
                                val reset = Http3StreamException(Http3Violation.StreamResetByPeer(0x10c))
                                reference.abandon(it, reset)
                                driven.abandon(it, reset)
                                met("abandoned")
                            }
                    }
                    if (driven.blocked > 0) met("blocked")
                    assertEquals(reference.ended, driven.ended, where)
                    assertEquals(reference.blocked, driven.blocked, where)
                    // Sections one insertion unblocks are acknowledged in either order.
                    assertEquals(reference.told.map { "$it" }.sorted(), driven.told.map { "$it" }.sorted(), where)
                    driven.told.forEach { met(it::class.simpleName!!) }
                    reference.told.clear()
                    driven.told.clear()
                    driven.ended.values.forEach {
                        met(
                            it.substringBefore('(').substringBefore(':').let { v ->
                                if (v.startsWith("[")) "fields" else v
                            },
                        )
                    }
                    reference.ended.clear()
                    driven.ended.clear()
                }
                reference.end()
            }
            // Where RFC 9204 §2.2.3 changed the answer: a live entry at or beyond the Required Insert Count, which 417f5cb97 read.
            assertTrue(
                RfcChanges.referenceBeyondRequiredInsertCount > 5,
                "references beyond: ${RfcChanges.referenceBeyondRequiredInsertCount}",
            )
            for (what in DECODER_MEETS) assertTrue((met[what] ?: 0) >= 10, "$what: met ${met[what]} times in $met")
        }

    private companion object {
        const val DECODER_SEEDS = 400
        const val DECODER_STEPS = 50

        // The digest of what 417f5cb97 sent for the same traffic, but for RFC 9204 §2.1.1 (it was c45604794e14731f before).
        const val BYTES_AT_THE_SPLIT = "bb437abc0e8acf48"

        val ENCODER_MEETS =
            listOf(
                "SetCapacity",
                "InsertWithNameRef",
                "InsertWithLiteralName",
                "Duplicate",
                "section with references",
                "table that evicted",
                "SectionAck taken",
                "SectionAck refused",
                "StreamCancellation taken",
                "InsertCountIncrement taken",
                "InsertCountIncrement refused",
            )
        val DECODER_MEETS =
            listOf(
                "flipped section",
                "instruction taken",
                "instruction refused",
                "abandoned",
                "blocked",
                "fields",
                "QpackDecompressionFailed",
                "QpackBlockedStreamsExceeded",
                "FieldSectionTooLarge",
                "SectionAck",
                "StreamCancellation",
                "InsertCountIncrement",
            )
    }
}
