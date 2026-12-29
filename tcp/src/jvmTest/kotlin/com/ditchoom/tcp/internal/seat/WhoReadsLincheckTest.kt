@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.io.HeldOver
import com.ditchoom.io.ReadInProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/** Whose the reads are, as the model asks for it. */
internal interface ModelledTurn {
    suspend fun reading(read: suspend () -> Unit)

    fun receiverTakes(push: () -> PushInstall): PushInstall

    val isNobodys: Boolean
}

internal class OneWordTurn : ModelledTurn {
    private val whoReads = WhoReads()

    override suspend fun reading(read: suspend () -> Unit) = whoReads.reading { read() }

    override fun receiverTakes(push: () -> PushInstall): PushInstall = whoReads.receiverTakes(push)

    override val isNobodys: Boolean get() = whoReads.readOr(taken = { false }) { true }
}

/** A control: looks whether nobody reads, and takes the reads in a second step. */
internal open class LooksThenTakes : ModelledTurn {
    private val word = AtomicReference(WhoReads.Reader.Nobody)

    private fun takes(who: WhoReads.Reader): Boolean {
        if (word.get() != WhoReads.Reader.Nobody) return false
        word.set(who)
        return true
    }

    override suspend fun reading(read: suspend () -> Unit) {
        if (!takes(WhoReads.Reader.Caller)) throw ReadInProgress()
        try {
            read()
        } finally {
            word.set(WhoReads.Reader.Nobody)
        }
    }

    override fun receiverTakes(push: () -> PushInstall): PushInstall {
        if (!takes(WhoReads.Reader.Receiver)) return PushInstall.Busy
        return push().also { if (it !== PushInstall.Installed) word.set(WhoReads.Reader.Nobody) }
    }

    override val isNobodys: Boolean get() = word.get() == WhoReads.Reader.Nobody
}

/** A control: a read that was cancelled keeps the reads. */
internal class KeepsThemWhenCancelled : ModelledTurn {
    private val word = AtomicReference(WhoReads.Reader.Nobody)

    override suspend fun reading(read: suspend () -> Unit) {
        if (!word.compareAndSet(WhoReads.Reader.Nobody, WhoReads.Reader.Caller)) throw ReadInProgress()
        try {
            read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            word.set(WhoReads.Reader.Nobody)
            throw e
        }
        word.set(WhoReads.Reader.Nobody)
    }

    override fun receiverTakes(push: () -> PushInstall): PushInstall {
        if (!word.compareAndSet(WhoReads.Reader.Nobody, WhoReads.Reader.Receiver)) return PushInstall.Busy
        return push().also { if (it !== PushInstall.Installed) word.set(WhoReads.Reader.Nobody) }
    }

    override val isNobodys: Boolean get() = word.get() == WhoReads.Reader.Nobody
}

/**
 * A control: a lock whose reads wait, and a word beside it that says a receiver has it for good. A read that comes between the receiver's lock
 * and its word waits for a lock that is never let go, and no end of the connection wakes it.
 */
internal class WaitsBehindTheReceiver : ModelledTurn {
    private val lock = Mutex()

    @Volatile
    private var receiving = false

    override suspend fun reading(read: suspend () -> Unit) {
        if (receiving) throw ReadInProgress()
        lock.withLock { read() }
    }

    override fun receiverTakes(push: () -> PushInstall): PushInstall {
        if (!lock.tryLock()) return PushInstall.Busy
        return push().also { if (it === PushInstall.Installed) receiving = true else lock.unlock() }
    }

    override val isNobodys: Boolean get() = !lock.isLocked
}

/**
 * Two readers, one of whom is cancelled, a receiver, a close and the peer's end, over the real [SeatReader]: whatever the order, one reads at a
 * time, nobody waits once the connection is over, and the reads are nobody's again unless a receiver has them.
 */
internal abstract class WhoReadsModel(
    private val turn: ModelledTurn,
) {
    private val reader = SeatReader(ScriptedChannel(), CountingChunks(), { })
    private val steps = SteppedDispatcher()
    private val first = Job()
    private val inside = AtomicInteger()
    private val together = AtomicInteger()
    private val waiting = AtomicInteger()
    private val receivers = AtomicInteger()
    private val failures = ConcurrentLinkedQueue<String>()

    @Volatile
    private var over = false

    @Operation(runOnce = true)
    fun firstReads() = read(first)

    @Operation(runOnce = true)
    fun secondReads() = read(Job())

    @Operation(runOnce = true)
    fun cancelsTheFirst() = first.cancel()

    /** What was handed to the readers' dispatcher: a wake, a cancel. */
    @Operation
    fun readersRun() = steps.runAll()

    @Operation(runOnce = true)
    fun receives() {
        turn
            .receiverTakes {
                entered()
                val put = reader.push(receiver, HeldOver.Nothing) { }
                if (put === PushInstall.Installed) receivers.incrementAndGet().let { } else left()
                put
            }.let { }
    }

    @Operation(runOnce = true)
    fun closes() {
        reader.fail(Closed())
        over = true
    }

    @Operation(runOnce = true)
    fun peerEnds() {
        reader.ended(StreamEnd.Known.PeerFinished)
        over = true
    }

    private fun entered() {
        if (inside.incrementAndGet() > 1) together.incrementAndGet()
    }

    private fun left() {
        inside.decrementAndGet()
    }

    private fun read(job: Job) {
        waiting.incrementAndGet()
        CoroutineScope(steps + job).launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                turn.reading {
                    entered()
                    try {
                        reader.read { EndOfStream() }.let { }
                    } finally {
                        left()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: ReadInProgress) {
                // Refused beside another: its answer.
            } catch (_: Closed) {
                // The close's.
            } catch (_: EndOfStream) {
                // The peer's.
            } catch (e: Throwable) {
                failures += e.toString()
            } finally {
                waiting.decrementAndGet()
            }
        }
    }

    @Validate
    fun oneAtATimeNobodyLeftWaitingAndTheReadsGivenBack() {
        steps.runAll()
        check(together.get() == 0) { "two read at once" }
        check(failures.isEmpty()) { "a read failed with something other than an end: $failures" }
        check(!over || waiting.get() == 0) { "a read waits though the connection is over" }
        if (waiting.get() == 0) check(turn.isNobodys == (receivers.get() == 0)) { "the reads were not given back" }
    }

    private companion object {
        /** Nothing is read for it: it is only put in. */
        val receiver = quietReceiver()
    }
}

internal class OneWordModel : WhoReadsModel(OneWordTurn())

internal class LooksThenTakesModel : WhoReadsModel(LooksThenTakes())

internal class KeepsThemWhenCancelledModel : WhoReadsModel(KeepsThemWhenCancelled())

internal class WaitsBehindTheReceiverModel : WhoReadsModel(WaitsBehindTheReceiver())

private fun meetings(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(10_000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(WhoReadsModel::firstReads)
                    actor(WhoReadsModel::readersRun)
                }
                thread { actor(WhoReadsModel::secondReads) }
                thread { actor(WhoReadsModel::cancelsTheFirst) }
            }
        }.addCustomScenario {
            parallel {
                thread {
                    actor(WhoReadsModel::firstReads)
                    actor(WhoReadsModel::readersRun)
                }
                thread {
                    actor(WhoReadsModel::receives)
                    actor(WhoReadsModel::closes)
                }
                thread { actor(WhoReadsModel::cancelsTheFirst) }
            }
        }.addCustomScenario {
            parallel {
                thread { actor(WhoReadsModel::firstReads) }
                thread { actor(WhoReadsModel::receives) }
                thread { actor(WhoReadsModel::peerEnds) }
            }
        }.addCustomScenario {
            parallel {
                thread { actor(WhoReadsModel::firstReads) }
                thread { actor(WhoReadsModel::secondReads) }
                thread { actor(WhoReadsModel::closes) }
            }
        }

class WhoReadsLincheckTest {
    @Test
    fun oneReadsAtATimeAndNobodyWaitsForTheReads() = meetings().check(OneWordModel::class.java)

    @Test
    fun readsTakenInTwoStepsAreGivenToTwo() {
        val failure = assertFailsWith<LincheckAssertionError> { meetings().check(LooksThenTakesModel::class.java) }
        assertContains(failure.message.orEmpty(), "two read at once")
    }

    @Test
    fun readsKeptByACancelledReadAreFound() {
        val failure = assertFailsWith<LincheckAssertionError> { meetings().check(KeepsThemWhenCancelledModel::class.java) }
        assertContains(failure.message.orEmpty(), "the reads were not given back")
    }

    @Test
    fun aReadThatWaitsBehindAReceiverIsNeverWoken() {
        val failure = assertFailsWith<LincheckAssertionError> { meetings().check(WaitsBehindTheReceiverModel::class.java) }
        assertContains(failure.message.orEmpty(), "a read waits though the connection is over")
    }
}
