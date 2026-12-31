@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.io.chunk.SendBudget
import com.ditchoom.io.chunk.WriteRoute
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.time.Duration

/**
 * Two writers on dispatchers of their own and the workers that run their flushes, model checked over the real [ChunkedSends]: append, flush and
 * the end of a write meet in every order. Once every flush that was asked for has run, all that was taken is with the link and nothing is owed;
 * and a `write` or a `flush` that answers success never does so while a message its own caller queued before it is still here.
 *
 * [ForgottenFlushModel] is the control: a dispatcher that loses what it is given. It must fail.
 */
abstract class AppendBesideAFlushModel {
    /** A dispatcher; [runOne] is a worker's turn. */
    protected open class Lane : CoroutineDispatcher() {
        private val queue = ConcurrentLinkedQueue<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            queue.add(block)
        }

        fun runOne(): Boolean {
            val block: Runnable? = queue.poll()
            block?.run()
            return block != null
        }
    }

    private class Link :
        WriteRoute,
        ThrownFailures {
        val sent = AtomicInteger()

        /** Which messages the link took, by their value. */
        val took = AtomicIntegerArray(MESSAGES)

        override val clock: Clock =
            object : Clock {
                override fun now(): Nanos = Nanos(0)

                override suspend fun sleepUntil(time: Nanos) = error("nobody waits")
            }

        override fun now(bytes: ReadBuffer): Any {
            while (bytes.hasRemaining()) {
                took.set(bytes.readByte().toInt(), 1)
                sent.incrementAndGet()
            }
            return Unit
        }

        override suspend fun writeGroup(
            buffers: List<ReadBuffer>,
            deadline: Duration,
        ) = error("not asked")

        override suspend fun write(
            bytes: ReadBuffer,
            deadline: Duration,
        ) = error("not asked")

        override fun failure(thrown: Throwable): TransferFailed = throw thrown
    }

    private object OneByte : Codec<Byte> {
        override val wireSize: WireSize = WireSize.exact(1.bytes)

        override fun encode(
            buffer: WriteBuffer,
            value: Byte,
            context: EncodeContext,
        ) {
            buffer.writeByte(value)
        }

        override fun decode(
            buffer: ReadBuffer,
            context: DecodeContext,
        ): Byte = error("only written")
    }

    protected abstract fun lane(): Lane

    private val one = lane()
    private val other = lane()
    private val link = Link()
    private val sends = ChunkedSends(link, link, { BufferFactory.managed() }, { SendBudget(64, 16, 32) }, one)
    private val taken = AtomicInteger()
    private val made = AtomicInteger()

    /** An answer that said more than was true. */
    private val broken = AtomicReference("")

    private fun queue(on: Lane): Int {
        val mine = made.incrementAndGet()
        if (sends.appendNow(OneByte, mine.toByte(), on) !== Unit) return NOT_QUEUED
        taken.incrementAndGet()
        return mine
    }

    private fun hasWentWith(
        mine: Int,
        what: String,
    ) {
        if (mine == NOT_QUEUED || link.took.get(mine) != 0) return
        broken.set("$what answered success, and message $mine its caller had queued is not out")
    }

    @Operation
    fun oneWrites() {
        queue(one)
    }

    @Operation
    fun theOtherWrites() {
        queue(other)
    }

    /** `queue`, then `write`, of one caller: the write goes only behind what its caller queued. One that must wait has taken nothing. */
    @Operation
    fun theOtherQueuesThenWrites() {
        val mine = queue(other)
        val plain = BufferFactory.managed().allocate(1.bytes)
        plain.writeByte(made.incrementAndGet().toByte())
        plain.resetForRead()
        if (sends.sendNow(plain, Deadline.UntilClosed) !== Unit) return
        taken.incrementAndGet()
        hasWentWith(mine, "a write")
    }

    /** `queue`, then `flush`, of one caller: whenever the flush answers success, at once or later, the message is out. */
    @Operation
    fun theOtherQueuesThenFlushes() {
        val mine = queue(other)
        val answered =
            Continuation<Any>(EmptyCoroutineContext) { answer -> if (answer.getOrThrow() === Unit) hasWentWith(mine, "a flush") }
        val flush: suspend () -> Any = { sends.flushed(Deadline.UntilClosed) }
        if (flush.startCoroutineUninterceptedOrReturn(answered) === Unit) hasWentWith(mine, "a flush")
    }

    @Operation
    fun aWorkerOfTheOneRuns() {
        one.runOne()
    }

    @Operation
    fun aWorkerOfTheOtherRuns() {
        other.runOne()
    }

    @Validate
    fun allThatWasTakenLeft() {
        while (one.runOne() || other.runOne()) Unit
        check(broken.get().isEmpty()) { broken.get() }
        check(link.sent.get() == taken.get() && sends.owedBytes() == 0L) {
            "taken ${taken.get()} B, sent ${link.sent.get()}, owed ${sends.owedBytes()} with no flush on its way"
        }
    }

    private companion object {
        const val NOT_QUEUED = 0
        const val MESSAGES = 32
    }
}

class RealFlushModel : AppendBesideAFlushModel() {
    override fun lane(): Lane = Lane()
}

class ForgottenFlushModel : AppendBesideAFlushModel() {
    private class Loses : Lane() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = Unit
    }

    override fun lane(): Lane = Loses()
}

class AppendBesideAFlushLincheckTest {
    private fun options(): ModelCheckingOptions =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(5_000)
            .addCustomScenario {
                initial { actor(AppendBesideAFlushModel::oneWrites) }
                parallel {
                    thread { actor(AppendBesideAFlushModel::theOtherWrites) }
                    thread { actor(AppendBesideAFlushModel::aWorkerOfTheOneRuns) }
                }
            }.addCustomScenario {
                parallel {
                    thread {
                        actor(AppendBesideAFlushModel::oneWrites)
                        actor(AppendBesideAFlushModel::aWorkerOfTheOneRuns)
                    }
                    thread {
                        actor(AppendBesideAFlushModel::theOtherWrites)
                        actor(AppendBesideAFlushModel::aWorkerOfTheOtherRuns)
                    }
                    thread { actor(AppendBesideAFlushModel::aWorkerOfTheOneRuns) }
                }
            }.addCustomScenario {
                initial { actor(AppendBesideAFlushModel::oneWrites) }
                parallel {
                    thread { actor(AppendBesideAFlushModel::oneWrites) }
                    thread { actor(AppendBesideAFlushModel::theOtherQueuesThenWrites) }
                    thread { actor(AppendBesideAFlushModel::aWorkerOfTheOneRuns) }
                }
            }.addCustomScenario {
                initial { actor(AppendBesideAFlushModel::oneWrites) }
                parallel {
                    thread { actor(AppendBesideAFlushModel::oneWrites) }
                    thread { actor(AppendBesideAFlushModel::theOtherQueuesThenFlushes) }
                    thread { actor(AppendBesideAFlushModel::aWorkerOfTheOneRuns) }
                }
            }

    @Test
    fun whatAWriteTookLeavesWithAFlush() {
        options().check(RealFlushModel::class.java)
    }

    @Test
    fun theModelSeesAFlushThatNeverRuns() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(ForgottenFlushModel::class.java) }
        assertContains(failure.message.orEmpty(), "with no flush on its way")
    }
}
