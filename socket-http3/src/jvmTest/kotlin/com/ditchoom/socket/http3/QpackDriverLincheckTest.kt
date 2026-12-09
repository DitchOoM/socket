package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.h3.CriticalStreamGuard
import com.ditchoom.http.h3.CriticalStreamType
import com.ditchoom.http.h3.HandwrittenQpack
import com.ditchoom.http.h3.Http3StreamId
import com.ditchoom.http.h3.InsertCount
import com.ditchoom.http.h3.QpackDecoder
import com.ditchoom.http.h3.QpackEncoder
import com.ditchoom.http.h3.QpackEncoderInstruction
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.QpackSectionRead
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.DSLScenarioBuilder
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import org.jetbrains.lincheck.datastructures.forClasses
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
    private val driver = QpackEncoderDriver(4096, 100) { sent.add(it) }

    init {
        atStart { driver.setCapacity(4096) }
    }

    override suspend fun encode(
        fields: List<QpackHeaderField>,
        streamId: Http3StreamId,
    ): ReadBuffer = driver.encodeSection(fields, streamId, pool)
}

/** Control: encoded one at a time, sent after the lock is let go, so two sections' inserts can leave in the other order. */
class SendsUnlockedModel : EncoderStreamModel() {
    private val encoder = QpackEncoder(4096, 100).also { it.setCapacity(4096) }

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

// --- the decoder: inserts and sections at once ---------------------------------------------------------------------------

private fun section(): ReadBuffer {
    val section = BufferFactory.managed().allocate(16)
    HandwrittenQpack.prefix(section, requiredInsertCount = 1, base = 1)
    HandwrittenQpack.integer(section, 0, prefixBits = 6, flags = 0x80)
    section.resetForRead()
    return section
}

/** Sections that need the first insert, and that insert. */
class DecoderDriverModel {
    private val driver = QpackDecoderDriver(QpackDecoder(4096), RecordingQpackDecoderStream())

    init {
        atStart { driver.applyEncoderInstruction(QpackEncoderInstruction.SetCapacity(4096)) }
    }

    @Operation
    suspend fun insert() = driver.applyEncoderInstruction(QpackEncoderInstruction.InsertWithLiteralName("x", "1"))

    @Operation
    suspend fun decode(): String =
        // Unconfined, so the wait's own coroutines run on the model's threads.
        withContext(Dispatchers.Unconfined) { driver.decodeSection(section(), Http3StreamId(0), null).toString() }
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

class QpackDecoderDriverLincheckTest {
    @Test
    fun noSectionMissesItsInsert() =
        named {
            parallel {
                thread { actor(DecoderDriverModel::decode) }
                thread { actor(DecoderDriverModel::insert) }
            }
        }.check(DecoderDriverModel::class.java)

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
