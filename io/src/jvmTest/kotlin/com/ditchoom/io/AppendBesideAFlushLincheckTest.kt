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
import com.ditchoom.outcome.Failure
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
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.time.Duration

/**
 * Two writers on dispatchers of their own and the workers that run their flushes, model checked over the real [ChunkedSends]: append, flush and
 * the end of a write meet in every order. Once every flush that was asked for has run, all that was taken is with the link and nothing is owed.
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

        override val clock: Clock =
            object : Clock {
                override fun now(): Nanos = Nanos(0)

                override suspend fun sleepUntil(time: Nanos) = error("nobody waits")
            }

        override fun now(bytes: ReadBuffer): Any {
            sent.addAndGet(bytes.remaining())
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

        override fun failure(thrown: Throwable): Failure = throw thrown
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

    private fun write(on: Lane) {
        if (sends.appendNow(OneByte, 7, on) === Unit) taken.incrementAndGet()
    }

    @Operation
    fun oneWrites() = write(one)

    @Operation
    fun theOtherWrites() = write(other)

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
        check(link.sent.get() == taken.get() && sends.owedBytes() == 0L) {
            "taken ${taken.get()} B, sent ${link.sent.get()}, owed ${sends.owedBytes()} with no flush on its way"
        }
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
