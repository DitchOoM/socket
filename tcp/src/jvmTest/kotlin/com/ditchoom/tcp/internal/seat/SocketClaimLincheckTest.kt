package com.ditchoom.tcp.internal.seat

import com.ditchoom.tcp.ClaimedSocket
import com.ditchoom.tcp.SocketClaim
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

internal class ModelSocket : ClaimedSocket {
    val closed = AtomicInteger()
    val reset = AtomicInteger()
}

/**
 * [SocketClaim] model checked as a connection drives it: a dial that ends with a socket, a close and a reset, each on its own thread. However
 * they interleave, the socket is closed once the connection was ended, and reset once a reset was asked for and the connection had it. A dial
 * that still waits when the connection ends is cut, and one that hands an open connection over has it open or its later end finds the socket.
 *
 * The control [LooksThenEnds] MUST fail: it decides from a look at the connection made before it ends it, so a dial that ends between the
 * two leaves a socket that nobody can close.
 */
abstract class SocketClaimModel {
    private val socket = ModelSocket()
    private val claim = SocketClaim<ModelSocket>()
    private val ended = AtomicInteger()

    internal abstract fun forReset(claim: SocketClaim<ModelSocket>): Any

    @Operation(nonParallelGroup = "dial")
    fun dialEnds() {
        if (claim.give(socket) == SocketClaim.Given.TooLate) socket.closed.set(1)
    }

    @Operation(nonParallelGroup = "dial")
    fun dialBegins() {
        if (claim.dials { cut.incrementAndGet() } == SocketClaim.Given.TooLate) cut.incrementAndGet()
    }

    /** As the opener does after its set-up: refused, it closes what it opened. */
    @Operation(nonParallelGroup = "dial")
    fun handsOver() {
        if (claim.opened() == SocketClaim.Given.TooLate) socket.closed.set(1)
    }

    @Operation(nonParallelGroup = "closer")
    fun close() {
        val end = claim.end()
        if (end is SocketClaim.End.First) (end.socket as ModelSocket).closed.set(1)
        ended.set(1)
    }

    @Operation(nonParallelGroup = "resetter")
    fun abort() {
        val had = forReset(claim)
        if (had is ModelSocket) {
            had.reset.set(1)
            had.closed.set(1)
        }
        ended.set(1)
    }

    /** After every thread: nothing dials any more, so a socket that is open here stays open. */
    @Operation(nonParallelGroup = "dial")
    fun over() {
        dialled.set(1)
    }

    private val dialled = AtomicInteger()
    private val cut = AtomicInteger()

    /** After every thread, of a dial that got no socket. */
    @Operation(nonParallelGroup = "dial")
    fun stillWaits() {
        waits.set(1)
    }

    private val waits = AtomicInteger()

    @Validate
    fun anEndedConnectionLeavesNoSocketOpen() {
        check(cut.get() <= 1) { "a dial was cut ${cut.get()} times" }
        if (waits.get() == 1) check(cut.get() == 1) { "the connection ended and its dial waits on" }
        if (dialled.get() == 0 || ended.get() == 0) return
        check(socket.closed.get() == 1) { "the connection ended and its socket is open: nobody can close it" }
    }
}

/** A dial that never gets a socket: an end beside its beginning ends its wait, once. */
class WaitsForEver : SocketClaimModel() {
    override fun forReset(claim: SocketClaim<ModelSocket>): Any = claim.end()
}

class DecidesFromTheEnd : SocketClaimModel() {
    override fun forReset(claim: SocketClaim<ModelSocket>): Any =
        when (val end = claim.end()) {
            is SocketClaim.End.OfSocket -> end.socket
            SocketClaim.End.NoSocket -> Unit
        }
}

class LooksThenEnds : SocketClaimModel() {
    override fun forReset(claim: SocketClaim<ModelSocket>): Any {
        val unconnected = claim.isUnconnected
        val end = claim.end()
        return if (!unconnected && end is SocketClaim.End.OfSocket) end.socket else Unit
    }
}

private fun options(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread { actor(SocketClaimModel::dialEnds) }
                thread { actor(SocketClaimModel::abort) }
            }
            post { actor(SocketClaimModel::over) }
        }.addCustomScenario {
            parallel {
                thread { actor(SocketClaimModel::dialEnds) }
                thread { actor(SocketClaimModel::close) }
                thread { actor(SocketClaimModel::abort) }
            }
            post { actor(SocketClaimModel::over) }
        }

private fun waiting(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread { actor(SocketClaimModel::dialBegins) }
                thread { actor(SocketClaimModel::close) }
                thread { actor(SocketClaimModel::abort) }
            }
            post { actor(SocketClaimModel::stillWaits) }
        }

private fun openings(): ModelCheckingOptions =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(5000)
        .addCustomScenario {
            parallel {
                thread {
                    actor(SocketClaimModel::dialBegins)
                    actor(SocketClaimModel::dialEnds)
                    actor(SocketClaimModel::handsOver)
                }
                thread { actor(SocketClaimModel::close) }
                thread { actor(SocketClaimModel::abort) }
            }
            post { actor(SocketClaimModel::over) }
        }

class SocketClaimLincheckTest {
    @Test
    fun anEndBesideTheBeginningOfADialEndsItsWaitOnce() = waiting().check(WaitsForEver::class.java)

    @Test
    fun anEndBesideAWholeOpenLeavesNoSocketOpen() = openings().check(DecidesFromTheEnd::class.java)

    @Test
    fun anEndBesideADialLeavesNoSocketOpen() = options().check(DecidesFromTheEnd::class.java)

    @Test
    fun aResetThatDecidesFromAnEarlierLookLeavesASocketNobodyCanClose() {
        val failure = assertFailsWith<LincheckAssertionError> { options().check(LooksThenEnds::class.java) }
        assertContains(failure.message.orEmpty(), "nobody can close it")
    }
}
