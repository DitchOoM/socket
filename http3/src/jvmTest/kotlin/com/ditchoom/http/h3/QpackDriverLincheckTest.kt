package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.h3.webtransport.read
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.lincheck.Lincheck
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.LincheckSettings
import org.jetbrains.lincheck.datastructures.DSLScenarioBuilder
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** Runs [block], which does not suspend, at a model's start. */
private fun atStart(block: suspend () -> Unit) = block.startCoroutine(Continuation(EmptyCoroutineContext) { it.getOrThrow() })

/**
 * [scenario] alone, switching threads around the table's work and never inside it: its one caller at a time is the
 * driver's lock, and its thousands of steps would hide the few places the driver can be interrupted.
 */
private fun named(scenario: DSLScenarioBuilder.() -> Unit) =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(1_000)
        .addGuarantee(forClasses(QpackEncoder::class, QpackDecoder::class).allMethods().treatAsAtomic())
        .addCustomScenario(scenario)

private fun options() =
    ModelCheckingOptions()
        .iterations(10)
        .invocationsPerIteration(1_000)
        .threads(2)
        .actorsPerThread(2)
        .actorsBefore(0)
        .actorsAfter(0)

// --- the encoder: what the peer reads off the encoder stream makes every section readable ---------------------------------

/** Sections encoded at once, each with an insert of its own; the peer then reads the stream, and every section. */
abstract class EncoderStreamModel {
    protected val sent = ConcurrentLinkedQueue<QpackEncoderInstruction>()
    private val sections = ConcurrentLinkedQueue<Pair<String, ReadBuffer>>()
    private val next = AtomicInteger(0)
    protected val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = BufferFactory.managed())

    protected abstract suspend fun encode(
        fields: List<QpackHeaderField>,
        streamId: Http3StreamId,
    ): ReadBuffer

    @Operation
    suspend fun request() {
        val n = next.getAndIncrement()
        sections.add("$n" to encode(listOf(QpackHeaderField("x", "$n")), Http3StreamId(4L * n)))
    }

    @Validate
    fun everySectionReadsAsItWasEncoded() {
        val peer = QpackDecoder(4096)
        sent.forEach(peer::receive)
        for ((value, section) in sections) {
            val at = section.position()
            val read = peer.read(section, null)
            section.position(at)
            check(read is QpackSectionRead.Fields) { "section $value waits for an insert never sent" }
            check(read.fields == listOf(QpackHeaderField("x", value))) { "section $value read as ${read.fields}" }
        }
    }
}

class EncoderDriverModel : EncoderStreamModel() {
    private val driver = QpackEncoderDriver(4096.bytes, 100) { sent.add(it) }

    init {
        atStart { driver.setCapacity(4096.bytes) }
    }

    override suspend fun encode(
        fields: List<QpackHeaderField>,
        streamId: Http3StreamId,
    ): ReadBuffer = driver.encodeSection(fields, streamId, pool).payload
}

/** Control: encoded one at a time, sent after the lock is let go, so two sections' inserts can leave in the other order. */
class SendsUnlockedModel : EncoderStreamModel() {
    private val encoder = QpackEncoder(4096.bytes, 100).also { it.setCapacity(4096.bytes) }

    override suspend fun encode(
        fields: List<QpackHeaderField>,
        streamId: Http3StreamId,
    ): ReadBuffer {
        val instructions = mutableListOf<QpackEncoderInstruction>()
        val section =
            synchronized(encoder) {
                encoder.sendInstructions { instructions += it }
                encoder.encodeSection(fields, streamId, pool).also { encoder.sendInstructions { instructions += it } }
            }
        sent.addAll(instructions)
        return section.payload
    }
}

class QpackEncoderDriverLincheckTest {
    private val twoRequests: DSLScenarioBuilder.() -> Unit = {
        parallel {
            thread { actor(EncoderStreamModel::request) }
            thread { actor(EncoderStreamModel::request) }
        }
    }

    @Test
    fun everySectionIsReadable() = named(twoRequests).check(EncoderDriverModel::class.java)

    @Test
    fun theControlSendsInsertsOutOfOrderAndIsCaught() {
        assertFailsWith<LincheckAssertionError> { named(twoRequests).check(SendsUnlockedModel::class.java) }
    }
}

// --- the encoder: a section no peer will let go of -----------------------------------------------------------------------

private val oneField = listOf(QpackHeaderField("x", "1"))

private fun encoderDriver(): QpackEncoderDriver =
    QpackEncoderDriver(4096.bytes, 100) { }.also { driver -> runBlocking { driver.setCapacity(4096.bytes) } }

// A few slots: the checker takes the loop that makes the default pool's for one that never ends.
private fun managedPool() = BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 4, factory = BufferFactory.managed())

/** The next request's section, given up unsent: what ended while another had the lock is let go before it is encoded. */
private fun QpackEncoderDriver.nextIsEncoded(pool: BufferPool) = runBlocking { encodeSection(oneField, Http3StreamId(400), pool).release() }

/** Stream 0's head is in its queue when the stream is reset with nothing of it handed to QUIC, [told] to the driver, as another request encodes. */
private fun neverReachedRun(told: (QpackEncoderDriver) -> Unit) {
    val driver = encoderDriver()
    val pool = managedPool()
    runBlocking {
        val head = driver.encodeSection(oneField, Http3StreamId(0), pool)
        head.queued()
        head.release()
    }
    val other = thread { runBlocking { driver.encodeSection(oneField, Http3StreamId(4), pool).release() } }
    val loop = thread { told(driver) }
    other.join()
    loop.join()
    driver.nextIsEncoded(pool)
    check(driver.outstandingStreams() == 0) { "${driver.outstandingStreams()} streams pinned for good" }
}

/** The peer cancels stream 0, once, as its head is encoded and sent: whichever is first, nothing of it stays. */
private fun cancelledRun(
    encode: (BufferPool) -> Unit,
    cancel: () -> Unit,
    outstanding: () -> Int,
) {
    val pool = managedPool()
    val handler = thread { encode(pool) }
    val reader = thread { cancel() }
    handler.join()
    reader.join()
    check(outstanding() == 0) { "${outstanding()} streams pinned for good" }
}

class QpackLetGoLincheckTest {
    private fun checked(run: () -> Unit) = Lincheck.runConcurrentTest(1_000, LincheckSettings { modelChecking() }) { run() }

    @Test
    fun aStreamThatNeverReachedThePeerIsLetGoWhoeverHasTheLock() = checked { neverReachedRun { it.neverReached(Http3StreamId(0)) } }

    @Test
    fun theControlThatIsNotToldPinsItsEntriesAndIsCaught() {
        assertFailsWith<LincheckAssertionError> { checked { neverReachedRun { } } }
    }

    @Test
    fun aCancellationAndItsStreamsHeadLeaveNothingInEitherOrder() =
        checked {
            val driver = encoderDriver()
            cancelledRun(
                encode = { pool ->
                    runBlocking {
                        val head = driver.encodeSection(oneField, Http3StreamId(0), pool)
                        head.queued()
                        head.release()
                    }
                },
                cancel = { runBlocking { driver.processDecoderInstruction(QpackDecoderInstruction.StreamCancellation(Http3StreamId(0))) } },
                outstanding = driver::outstandingStreams,
            )
        }

    @Test
    fun theControlThatForgetsAnEarlyCancellationIsCaught() {
        assertFailsWith<LincheckAssertionError> {
            checked {
                val encoder = QpackEncoder(4096.bytes, 100).also { it.setCapacity(4096.bytes) }
                encoder.sendInstructions { }
                cancelledRun(
                    encode = { pool ->
                        synchronized(encoder) {
                            encoder.encodeSection(oneField, Http3StreamId(0), pool)
                            encoder.sendInstructions { }
                        }
                    },
                    cancel = { synchronized(encoder) { encoder.letGoOf(Http3StreamId(0)) } },
                    outstanding = { encoder.outstandingStreams },
                )
            }
        }
    }
}

// --- the decoder: inserts and sections at once ---------------------------------------------------------------------------

private fun section(): ReadBuffer {
    val section = BufferFactory.managed().allocate(16.bytes)
    HandwrittenQpack.prefix(section, requiredInsertCount = 1, base = 1)
    HandwrittenQpack.integer(section, 0, prefixBits = 6, flags = 0x80)
    section.resetForRead()
    return section
}

/** Control: the waiter is registered after it was found blocked, with no second look, so an insert between is missed. */
class MissedInsertModel {
    private val decoder = QpackDecoder(4096).also { it.receive(QpackEncoderInstruction.SetCapacity(4096)) }
    private val count = AtomicReference(InsertCount.ZERO)
    private val waiters = ConcurrentLinkedQueue<Continuation<Unit>>()

    @Operation
    fun insert() {
        synchronized(decoder) {
            decoder.receive(QpackEncoderInstruction.InsertWithLiteralName("x", "1"))
            count.set(decoder.insertCount)
        }
        while (true) (waiters.poll() ?: break).resume(Unit)
    }

    @Operation
    suspend fun decode(): String {
        val section = section()
        when (val read = synchronized(decoder) { decoder.read(section, null) }) {
            is QpackSectionRead.Fields -> return read.fields.toString()
            is QpackSectionRead.TooLarge -> error("too large")
            is QpackSectionRead.Blocked -> {
                suspendCancellableCoroutine { waiters.add(it) }
                return synchronized(decoder) { (decoder.resume(read, section, null) as QpackSectionRead.Fields).fields.toString() }
            }
        }
    }
}

/**
 * A section that needs the first insert, and that insert, each on a thread of its own with its coroutines in a loop the
 * other thread wakes. As checked operations, a decode that waited would be resumed on the thread of the insert that wakes
 * it, which the checker's per-thread call stacks do not follow.
 */
private fun decoderDriverRun() {
    val driver = QpackDecoderDriver(QpackDecoder(4096), RecordingQpackDecoderStream())
    runBlocking { driver.applyEncoderInstruction(QpackEncoderInstruction.SetCapacity(4096)) }
    var decoded: List<QpackHeaderField>? = null
    val decoder = thread { decoded = runBlocking { driver.decodeSection(section(), Http3StreamId(0), null) } }
    val inserter =
        thread { runBlocking { driver.applyEncoderInstruction(QpackEncoderInstruction.InsertWithLiteralName("x", "1")) } }
    decoder.join()
    inserter.join()
    check(decoded == listOf(QpackHeaderField("x", "1"))) { "decoded $decoded" }
}

class QpackDecoderDriverLincheckTest {
    @Test
    fun noSectionMissesItsInsert() = Lincheck.runConcurrentTest(1_000, LincheckSettings { modelChecking() }) { decoderDriverRun() }

    @Test
    fun theControlMissesAnInsertAndIsCaught() {
        assertFailsWith<LincheckAssertionError> {
            named {
                parallel {
                    thread { actor(MissedInsertModel::decode) }
                    thread { actor(MissedInsertModel::insert) }
                }
            }.check(MissedInsertModel::class.java)
        }
    }
}

// --- the decoder stream: no acknowledgment after the cancellation ------------------------------------------------------------

/**
 * A section of [acknowledged] is acknowledged as its stream, [abandoned], is abandoned from two places at once: one cancellation
 * goes out, and no acknowledgment after it. The two are the same stream's; a control has them not know of each other.
 */
private fun acknowledgeOrCancelRun(
    acknowledged: StreamSections,
    abandoned: StreamSections,
) {
    val stream = RecordingQpackDecoderStream()
    val reader = thread { runBlocking { stream.acknowledgeSection(acknowledged, InsertCount(1)) } }
    val caller = thread { stream.abandoned(abandoned) }
    stream.abandoned(abandoned)
    reader.join()
    caller.join()
    check(stream.written.count { it is QpackDecoderInstruction.StreamCancellation } == 1) { "cancelled once: ${stream.written}" }
    check(stream.written.last() is QpackDecoderInstruction.StreamCancellation) { "acknowledged after its cancellation: ${stream.written}" }
}

class QpackAcknowledgeOrCancelLincheckTest {
    private val id = Http3StreamId(0)

    @Test
    fun noAcknowledgmentFollowsItsStreamsCancellation() =
        Lincheck.runConcurrentTest(1_000, LincheckSettings { modelChecking() }) {
            val sections = StreamSections(id)
            acknowledgeOrCancelRun(sections, sections)
        }

    @Test
    fun theControlAcknowledgesAfterTheCancellationAndIsCaught() {
        assertFailsWith<LincheckAssertionError> {
            Lincheck.runConcurrentTest(1_000, LincheckSettings { modelChecking() }) {
                acknowledgeOrCancelRun(StreamSections(id), StreamSections(id))
            }
        }
    }
}

// --- critical streams: each claimed once -----------------------------------------------------------------------------------

class CriticalStreamGuardModel {
    private val guard = CriticalStreamGuard()

    @Operation
    fun control(): String? = guard.claim(CriticalStreamType.CONTROL)?.toString()

    @Operation
    fun encoder(): String? = guard.claim(CriticalStreamType.QPACK_ENCODER)?.toString()
}

/** Control: what is claimed read and then written, so two racing claims can both be first, or one be lost. */
class ReadThenWriteGuardModel {
    private val claimed = AtomicInteger(0)

    private fun claim(bit: Int): Boolean {
        val now = claimed.get()
        if (now and bit != 0) return false
        claimed.set(now or bit)
        return true
    }

    @Operation
    fun control(): Boolean = claim(1)

    @Operation
    fun encoder(): Boolean = claim(2)
}

class CriticalStreamGuardLincheckTest {
    @Test
    fun eachStreamIsClaimedOnce() = options().check(CriticalStreamGuardModel::class.java)

    @Test
    fun theControlClaimsOneTwiceAndIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(ReadThenWriteGuardModel::class.java) }
    }
}
