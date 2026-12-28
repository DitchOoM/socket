@file:OptIn(InternalSocketApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.ScopedRead
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.awaitCancellation
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Two requests of one connection over the real [RequestsInFlight] and [H3Stream]s: one is given up by its caller while its reader meets the
 * peer's reset, the other begins, and the connection's end refuses new ones, waits for those there are and cuts them, each on a thread of
 * its own. Whatever the order: a stream's directions are each left once, its QPACK sections are let go of once, a place is given back once,
 * and whoever waits for the last request is told.
 *
 * [LooksOnceModel] is the control: an end that looks at the count and then waits. It must fail.
 */
internal abstract class RequestsInFlightModel {
    private class Peer :
        OwnedStream by StalledStream(emptyList()),
        PeerSees {
        val resets = AtomicInteger()
        val stops = AtomicInteger()

        override fun reset(code: Long) {
            resets.incrementAndGet()
        }

        override fun stopped(code: Long) {
            stops.incrementAndGet()
        }
    }

    private inner class Request(
        id: Long,
    ) {
        val peer = Peer()
        val letGo = AtomicInteger()
        val stream =
            H3Stream.both(FakeStream(id, peer), BufferFactory.managed(), TransportConfig.Default, abandoned = {
                letGo.incrementAndGet()
            })
    }

    internal val flights = RequestsInFlight()
    private val first = Request(0).also { check(it.stream.joinFlight(flights)) }
    private val second = Request(4)
    private val asked = AtomicInteger()
    private val told = AtomicInteger()

    protected abstract suspend fun awaitsNone()

    @Operation(runOnce = true)
    fun firstIsGivenUp() = first.stream.endRequest(CODE, ResetWhy.Cancelled)

    @Operation(runOnce = true)
    fun firstIsResetByThePeer() = first.stream.readMet(ScopedRead.End.PeerReset(QuicAppErrorCode(CODE)))

    @Operation(runOnce = true)
    fun secondBeginsAndEnds() {
        if (second.stream.joinFlight(flights)) second.stream.flightSent()
        second.stream.endRequest(CODE, ResetWhy.Cancelled)
    }

    @Operation(runOnce = true)
    fun ends() {
        flights.refuseNew()
        asked.incrementAndGet()
        val wait: suspend () -> Unit = ::awaitsNone
        wait.startCoroutine(
            object : Continuation<Unit> {
                override val context: CoroutineContext get() = EmptyCoroutineContext

                override fun resumeWith(result: Result<Unit>) {
                    result.getOrThrow()
                    told.incrementAndGet()
                }
            },
        )
    }

    @Operation(runOnce = true)
    fun cuts() = flights.cutAll(CODE, ResetWhy.Cancelled)

    @Validate
    fun eachIsLeftOnceAndTheEndIsTold() {
        first.stream.endRequest(CODE, ResetWhy.Cancelled)
        second.stream.endRequest(CODE, ResetWhy.Cancelled)
        for (request in listOf(first, second)) {
            check(request.peer.resets.get() == 1) { "resets: ${request.peer.resets.get()}" }
            check(request.peer.stops.get() <= 1) { "stops: ${request.peer.stops.get()}" }
            check(request.letGo.get() == 1) { "sections let go of ${request.letGo.get()} times" }
        }
        check(flights.count == 0) { "in flight at the end: ${flights.count}" }
        check(told.get() == asked.get()) { "nobody told the end that no request is left" }
    }

    private companion object {
        const val CODE = Http3ErrorCode.REQUEST_CANCELLED
    }
}

internal class RealRequestsInFlightModel : RequestsInFlightModel() {
    override suspend fun awaitsNone() = flights.awaitNone()
}

internal class LooksOnceModel : RequestsInFlightModel() {
    override suspend fun awaitsNone() {
        if (flights.count != 0) awaitCancellation()
    }
}

private fun options() =
    ModelCheckingOptions()
        .iterations(0)
        .invocationsPerIteration(3_000)
        .addCustomScenario {
            parallel {
                thread { actor(RequestsInFlightModel::firstIsGivenUp) }
                thread { actor(RequestsInFlightModel::firstIsResetByThePeer) }
                thread {
                    actor(RequestsInFlightModel::ends)
                    actor(RequestsInFlightModel::cuts)
                }
            }
        }.addCustomScenario {
            parallel {
                thread { actor(RequestsInFlightModel::secondBeginsAndEnds) }
                thread { actor(RequestsInFlightModel::firstIsGivenUp) }
                thread { actor(RequestsInFlightModel::ends) }
            }
        }

class RequestsInFlightLincheckTest {
    @Test
    fun aRequestLeavesOnceAndTheEndHearsOfTheLast() = options().check(RealRequestsInFlightModel::class.java)
}

class LooksOnceLincheckTest {
    @Test
    fun anEndThatNobodyTellsIsCaught() {
        assertFailsWith<LincheckAssertionError> { options().check(LooksOnceModel::class.java) }.let { }
    }
}
