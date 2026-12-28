package com.ditchoom.http.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.Method
import com.ditchoom.sansio.call.ReplaySafety
import com.ditchoom.sansio.testkit.VirtualClock
import com.ditchoom.sansio.testkit.VirtualTransport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * One connection of a pool of two, lent: the lane gives it back as its caller is resumed and calls again, and may have
 * left meanwhile. The real [Pool] on a dispatcher that runs nothing, so no dial gets past its slot.
 */
abstract class LentConnection {
    private object Never : CoroutineDispatcher() {
        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) = Unit
    }

    private val http =
        httpForTest(
            VirtualTransport(VirtualClock()),
            com.ditchoom.http.Origin
                .Http("example.test"),
            BufferFactory.managed(),
            HttpSettings.Default
                .withDispatcher(
                    Never,
                ).withPool(PoolLimits.Default.withMaxConnections(2)),
            Pool.NoPause,
        )
    internal val pool = http.pool
    private val first = http.begin(GET).also { check(pool.tryAcquire(it, false) == Pool.GOT) }
    internal val conn = first.lease.on as Conn
    private val lease = first.lease.token
    private val next = http.begin(GET)
    private val ended = AtomicInteger(0)
    private val called = AtomicInteger(0)
    private val resumed = AtomicInteger(0)
    private val caller =
        object : Continuation<Unit> {
            override val context: CoroutineContext get() = EmptyCoroutineContext

            override fun resumeWith(result: Result<Unit>) = resumed.set(1)
        }

    internal abstract fun giveBack(
        lease: Long,
        caller: Continuation<Unit>,
    )

    /** The lane: the response ended. */
    fun end() {
        if (ended.compareAndSet(0, 1)) giveBack(lease, caller)
    }

    /** The caller: once resumed, its next call. */
    fun callAgain(): String {
        if (resumed.get() == 0 || !called.compareAndSet(0, 1)) return "fine"
        check(pool.tryAcquire(next, false) == Pool.GOT)
        // Another connection, though nothing had ended this one.
        return if (next.lease.on !== conn && conn.lease.load() != Conn.RETIRED) "dialled another" else "fine"
    }

    /** The caller leaves. */
    fun leave() = pool.retire(conn, lease).let { }
}

/**
 * Linearizable against the same calls run in order, where a caller the lane resumed finds its connection idle, and dials
 * another only when its leaving ended that one.
 */
internal class GiveBackModel : LentConnection() {
    override fun giveBack(
        lease: Long,
        caller: Continuation<Unit>,
    ) = pool.giveBack(conn, lease, true, Pool.NO_KEEP_ALIVE, caller)

    @Operation(runOnce = true)
    fun ends() = end()

    @Operation
    fun calls(): String = callAgain()

    @Operation(runOnce = true)
    fun leaves() = leave()
}

/** The client closes while the connection is given back: whichever is first, a closed client is left with no idle connection. */
internal class CloseAsItIsGivenBackModel : LentConnection() {
    private val closed = AtomicInteger(0)

    override fun giveBack(
        lease: Long,
        caller: Continuation<Unit>,
    ) = pool.giveBack(conn, lease, true, Pool.NO_KEEP_ALIVE, caller)

    @Operation(runOnce = true)
    fun ends() = end()

    @Operation(runOnce = true)
    fun closes() {
        pool.stopLending()
        closed.set(1)
    }

    @Validate
    fun nothingIsIdleInAClosedPool() = check(closed.get() == 0 || pool.idleCount() == 0) { "an idle connection nobody will close" }
}

/** Control: the caller resumed and the connection given back after, as it once was. */
internal class ResumeFirstModel : LentConnection() {
    override fun giveBack(
        lease: Long,
        caller: Continuation<Unit>,
    ) {
        caller.resumeWith(Result.success(Unit))
        pool.giveBack(conn, lease, true, Pool.NO_KEEP_ALIVE, Answered)
    }

    @Operation(runOnce = true)
    fun ends() = end()

    @Operation
    fun calls(): String = callAgain()
}

private val GET = Route(Method.Get, ReplaySafety.Safe)

private fun options() =
    ModelCheckingOptions()
        .iterations(30)
        .invocationsPerIteration(1_000)
        .threads(2)
        .actorsPerThread(2)
        .actorsBefore(0)
        .actorsAfter(1)

class GiveBackLincheckTest {
    @Test
    fun aResumedCallerFindsItsConnectionIdle() = options().check(GiveBackModel::class.java)
}

class CloseAsItIsGivenBackLincheckTest {
    @Test
    fun aClosedPoolKeepsNoIdleConnection() =
        ModelCheckingOptions()
            .iterations(0)
            .invocationsPerIteration(3_000)
            .addCustomScenario {
                parallel {
                    thread { actor(CloseAsItIsGivenBackModel::ends) }
                    thread { actor(CloseAsItIsGivenBackModel::closes) }
                }
            }.check(CloseAsItIsGivenBackModel::class.java)
}

class ResumeFirstLincheckTest {
    @Test
    fun theControlDialsAnotherAndIsCaught() {
        val caught = assertFailsWith<LincheckAssertionError> { options().check(ResumeFirstModel::class.java) }
        assertContains(caught.message.orEmpty(), "dialled another")
    }
}
