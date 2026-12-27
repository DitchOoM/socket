package com.ditchoom.transport

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.outcome.FailureKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * RFC 8305 §5 under virtual time: every case asserts *when* attempts start and which of them end
 * up open, not merely that something connected. The scripted attempt answers each candidate the
 * way a real address would — silence, a fast refusal, a connect after one round trip, or a failure
 * about the peer itself.
 */
@OptIn(InternalSocketApi::class)
class ConnectRaceTests {
    private sealed interface Address {
        /** Never answers; a SYN into a blackhole. */
        data object Silent : Address

        /** Refuses after [after]. */
        data class Refuses(
            val after: Duration,
        ) : Address

        /** Connects after [after]. */
        data class Connects(
            val after: Duration,
        ) : Address

        /**
         * Connects after [after] even once cancelled, the way a platform callback fires after the
         * race has moved on, and then closes as [closing] says.
         */
        data class ConnectsRegardless(
            val after: Duration,
            val closing: Closing = Closing.Quietly,
        ) : Address

        /** Presents a certificate the client rejects after [after]: about the peer, so no other address can do better. */
        data class Fatal(
            val after: Duration,
        ) : Address
    }

    private enum class Closing {
        Quietly,
        Throwing,
    }

    private class Refused(
        val address: Address,
    ) : RuntimeException("refused by $address")

    private class CloseFailed : RuntimeException("close failed")

    private class Connection(
        val address: Address,
    ) {
        var closed = false
    }

    /** What the race did, in virtual milliseconds. */
    private class Script(
        private val scope: TestScope,
    ) {
        val startedAt = ArrayList<Long>()
        val closed = ArrayList<Address>()
        val cancelled = ArrayList<Address>()

        suspend fun attempt(address: Address): Connection {
            startedAt += scope.testScheduler.currentTime
            try {
                when (address) {
                    Address.Silent -> delay(1.seconds * 3600)
                    is Address.Refuses -> {
                        delay(address.after)
                        throw Refused(address)
                    }
                    is Address.Connects -> delay(address.after)
                    is Address.ConnectsRegardless -> withContext(NonCancellable) { delay(address.after) }
                    is Address.Fatal -> {
                        delay(address.after)
                        throw TransportException(
                            TlsFault.CertificateInvalid(PlatformDetail.Text("the peer's certificate is not trusted")),
                        )
                    }
                }
            } finally {
                if (!currentCoroutineContext().isActive) cancelled += address
            }
            return Connection(address)
        }

        suspend fun close(connection: Connection) {
            connection.closed = true
            closed += connection.address
            val address = connection.address
            if (address is Address.ConnectsRegardless && address.closing == Closing.Throwing) throw CloseFailed()
        }
    }

    private suspend fun TestScope.race(
        vararg addresses: Address,
        pacing: ConnectPacing = (ConnectPacing.Staggered.of(250.milliseconds) as ConnectPacing.Staggered.Made.Ok).pacing,
        script: Script = Script(this),
    ): Pair<Connection, Script> =
        connectRace(addresses.toList(), { DIALED }, pacing, AttemptVerdict::of, script::close, script::attempt) to script

    @Test
    fun theNextAttemptStartsOneDelayAfterASilentFirst() =
        runTest {
            val (connection, script) = race(Address.Silent, Address.Connects(20.milliseconds))

            assertEquals(listOf(0L, 250L), script.startedAt)
            assertEquals(270L, testScheduler.currentTime, "one attempt delay plus one round trip, not one connect timeout")
            assertEquals(Address.Connects(20.milliseconds), connection.address)
            assertEquals(emptyList<Address>(), script.closed, "the silent attempt was cancelled, so there was nothing to close")
        }

    @Test
    fun aFastRefusalStartsTheNextAttemptAtOnce() =
        runTest {
            val (_, script) = race(Address.Refuses(30.milliseconds), Address.Connects(10.milliseconds))

            assertEquals(listOf(0L, 30L), script.startedAt)
            assertEquals(40L, testScheduler.currentTime)
        }

    @Test
    fun anInstantNetworkUnreachableFromTheFirstAddressFallsBackToTheNext() =
        runTest {
            // ENETUNREACH from a host with no route to the first address arrives at once, with no ICMP and no timeout.
            val unreachable =
                TransportException(
                    TransportFailure.Connect.NetworkUnreachable(DIALED, PlatformDetail.Text("Network is unreachable (errno=101)")),
                )
            for (pacing in listOf(
                (ConnectPacing.Staggered.of(250.milliseconds) as ConnectPacing.Staggered.Made.Ok).pacing,
                ConnectPacing.Sequential,
                ConnectPacing.Simultaneous,
            )) {
                val started = ArrayList<Int>()
                val won =
                    connectRace(listOf(0, 1), { DIALED }, pacing, AttemptVerdict::of, close = { _: Int -> }) { candidate ->
                        started += candidate
                        if (candidate == 0) throw unreachable
                        candidate
                    }
                assertEquals(1, won, "$pacing: the second address answers")
                assertEquals(listOf(0, 1), started.sorted(), "$pacing: both were tried")
                assertEquals(0L, testScheduler.currentTime, "$pacing: the fallback waited for nothing")
            }
        }

    @Test
    fun aPortUnreachableHintOnTheFirstAttemptStartsTheNextAtOnceAndNeverEndsTheFirst() =
        runTest {
            // The network says port unreachable 30 ms in: a hint, so the first attempt goes on, and the second starts now, not at 250.
            val started = ArrayList<Pair<Int, Long>>()
            val first = CompletableDeferred<Unit>()
            val won =
                connectRace(
                    listOf(0, 1),
                    { DIALED },
                    (ConnectPacing.Staggered.of(250.milliseconds) as ConnectPacing.Staggered.Made.Ok).pacing,
                    AttemptVerdict::of,
                    close = { _: Int -> },
                ) { candidate ->
                    started += candidate to testScheduler.currentTime
                    if (candidate == 0) {
                        delay(30.milliseconds)
                        currentCoroutineContext()[AttemptHint]!!.portUnreachable()
                        first.complete(Unit)
                        delay(1.seconds * 3600)
                    }
                    delay(10.milliseconds)
                    candidate
                }
            assertEquals(1, won)
            assertEquals(listOf(0 to 0L, 1 to 30L), started, "the next address started at the hint")
            assertEquals(40L, testScheduler.currentTime)
        }

    @Test
    fun aPortUnreachableHintOnTheLastAddressChangesNothing() =
        runTest {
            // Only one address left: the hint is a hint, so the attempt keeps its own time limit and is not failed by it.
            val failure =
                assertFailsWith<Refused> {
                    connectRace(
                        listOf(0),
                        { DIALED },
                        (ConnectPacing.Staggered.of(250.milliseconds) as ConnectPacing.Staggered.Made.Ok).pacing,
                        AttemptVerdict::of,
                        close = { _: Int -> },
                    ) {
                        currentCoroutineContext()[AttemptHint]!!.portUnreachable()
                        delay(5.seconds)
                        throw Refused(Address.Refuses(5.seconds))
                    }
                }
            assertEquals(Address.Refuses(5.seconds), failure.address)
            assertEquals(5000L, testScheduler.currentTime, "the attempt ran to its own end")
        }

    @Test
    fun aSuccessStopsThePacing() =
        runTest {
            val (connection, script) = race(Address.Connects(100.milliseconds), Address.Connects(1.milliseconds))

            assertEquals(listOf(0L), script.startedAt, "the second address is never tried")
            assertEquals(Address.Connects(100.milliseconds), connection.address)
        }

    @Test
    fun aConnectionThatCompletesAfterLosingIsClosedNotLeaked() =
        runTest {
            // The second wins at 270; the first, cancelled then, still completes at 300 and is closed.
            val (connection, script) = race(Address.ConnectsRegardless(300.milliseconds), Address.Connects(20.milliseconds))

            assertEquals(Address.Connects(20.milliseconds), connection.address)
            assertEquals(listOf(0L, 250L), script.startedAt)
            assertEquals(300L, testScheduler.currentTime, "the race waits for the late completion, so nothing outlives it")
            assertEquals(listOf<Address>(Address.ConnectsRegardless(300.milliseconds)), script.closed)
            assertEquals(listOf<Address>(Address.ConnectsRegardless(300.milliseconds)), script.cancelled)
            assertEquals(false, connection.closed, "the winner stays open")
        }

    @Test
    fun aConnectionThatCompletesAfterTheCallerWasCancelledIsClosedNotLeaked() =
        runTest {
            // The platform's connect fires after the caller gave up: nobody receives the connection, so the race closes it.
            val script = Script(this)
            val caller =
                async {
                    connectRace(
                        listOf(Address.ConnectsRegardless(100.milliseconds)),
                        { DIALED },
                        (ConnectPacing.Staggered.of(250.milliseconds) as ConnectPacing.Staggered.Made.Ok).pacing,
                        AttemptVerdict::of,
                        script::close,
                        script::attempt,
                    )
                }
            delay(50.milliseconds)
            caller.cancel()
            caller.join()

            assertEquals(100L, testScheduler.currentTime, "the race waits for the late completion, so nothing outlives it")
            assertEquals(
                listOf<Address>(Address.ConnectsRegardless(100.milliseconds)),
                script.closed,
                "a connection nobody received is closed",
            )
        }

    @Test
    fun aLoserWhoseCloseThrowsDoesNotCostTheWinner() =
        runTest {
            val (connection, script) =
                race(Address.ConnectsRegardless(300.milliseconds, Closing.Throwing), Address.Connects(20.milliseconds))

            assertEquals(Address.Connects(20.milliseconds), connection.address)
            assertEquals(300L, testScheduler.currentTime)
            assertEquals(listOf<Address>(Address.ConnectsRegardless(300.milliseconds, Closing.Throwing)), script.closed)
            assertEquals(false, connection.closed, "the winner stays open")
        }

    @Test
    fun whenEveryAttemptFailsTheLastFailureIsTheError() =
        runTest {
            val script = Script(this)
            val error =
                assertFailsWith<Refused> {
                    race(
                        Address.Refuses(400.milliseconds),
                        Address.Refuses(10.milliseconds),
                        Address.Refuses(500.milliseconds),
                        script = script,
                    )
                }

            assertEquals(listOf(0L, 250L, 260L), script.startedAt, "the second's refusal at 260 starts the third at once")
            assertEquals(Address.Refuses(500.milliseconds), error.address, "the third fails last, at 760")
            assertEquals(760L, testScheduler.currentTime)
        }

    @Test
    fun aFatalFailureEndsTheRaceBeforeTheNextAttemptStarts() =
        runTest {
            val script = Script(this)
            assertFailsWithFailure<TransportFailure.Tls> {
                race(Address.Fatal(50.milliseconds), Address.Connects(1.milliseconds), script = script)
            }

            assertEquals(listOf(0L), script.startedAt)
            assertEquals(50L, testScheduler.currentTime)
        }

    @Test
    fun aFatalFailureOnALaterAttemptCancelsTheEarlierOne() =
        runTest {
            val script = Script(this)
            assertFailsWithFailure<TransportFailure.Tls> { race(Address.Silent, Address.Fatal(10.milliseconds), script = script) }

            assertEquals(listOf(0L, 250L), script.startedAt)
            assertEquals(260L, testScheduler.currentTime, "the silent attempt did not hold the race open")
        }

    @Test
    fun aBadCertificateIsFatalUnderTheDefaultPolicyAndCancelsTheOthers() =
        runTest {
            val script = Script(this)
            val error =
                assertFailsWithFailure<TransportFailure.Tls> {
                    race(Address.Silent, Address.Fatal(10.milliseconds), Address.Connects(1.milliseconds), script = script)
                }

            assertEquals<FailureKind>(FailureKind.notSecure, error.kind)
            assertEquals(listOf(0L, 250L), script.startedAt, "the third address is never tried")
            assertEquals(260L, testScheduler.currentTime, "the silent attempt did not hold the race open")
            assertEquals(listOf<Address>(Address.Silent), script.cancelled)
        }

    @Test
    fun aConnectionThatCompletesAfterAFatalFailureIsClosed() =
        runTest {
            // The fatal lands at 270 (started at 250); the first attempt still completes at 300.
            val script = Script(this)
            assertFailsWithFailure<TransportFailure.Tls> {
                race(
                    Address.ConnectsRegardless(300.milliseconds),
                    Address.Fatal(20.milliseconds),
                    script = script,
                )
            }

            assertEquals(300L, testScheduler.currentTime, "the race waits for the late completion, so nothing outlives it")
            assertEquals(listOf<Address>(Address.ConnectsRegardless(300.milliseconds)), script.closed)
        }

    @Test
    fun sequentialPacingWaitsForAFailureBeforeTheNext() =
        runTest {
            val (connection, script) =
                race(
                    Address.Refuses(400.milliseconds),
                    Address.Connects(10.milliseconds),
                    pacing = ConnectPacing.Sequential,
                )

            assertEquals(listOf(0L, 400L), script.startedAt)
            assertEquals(410L, testScheduler.currentTime)
            assertEquals(Address.Connects(10.milliseconds), connection.address)
        }

    @Test
    fun sequentialPacingStopsAtAFatalFailure() =
        runTest {
            val script = Script(this)
            assertFailsWithFailure<TransportFailure.Tls> {
                race(Address.Fatal(5.milliseconds), Address.Connects(1.milliseconds), pacing = ConnectPacing.Sequential, script = script)
            }

            assertEquals(listOf(0L), script.startedAt)
        }

    @Test
    fun cancellingTheConnectCancelsEveryAttempt() =
        runTest {
            val script = Script(this)
            val connect = async { race(Address.Silent, Address.Silent, script = script) }
            advanceTimeBy(300.milliseconds)
            connect.cancel()

            assertFailsWith<CancellationException> { connect.await() }
            assertEquals(listOf(0L, 250L), script.startedAt)
            assertEquals(listOf<Address>(Address.Silent, Address.Silent), script.cancelled)
            assertEquals(emptyList<Address>(), script.closed)
        }

    @Test
    fun anAttemptDelayIsWithinTheRfcBounds() {
        assertEquals(Duration.ZERO, assertIs<ConnectPacing.Staggered.Made.TooShort>(ConnectPacing.Staggered.of(Duration.ZERO)).given)
        val belowMin = ConnectPacing.Staggered.MIN - 1.nanoseconds
        assertEquals(belowMin, assertIs<ConnectPacing.Staggered.Made.TooShort>(ConnectPacing.Staggered.of(belowMin)).given)
        val aboveMax = ConnectPacing.Staggered.MAX + 1.nanoseconds
        assertEquals(aboveMax, assertIs<ConnectPacing.Staggered.Made.TooLong>(ConnectPacing.Staggered.of(aboveMax)).given)
        assertEquals(
            ConnectPacing.Staggered.MIN,
            assertIs<ConnectPacing.Staggered.Made.Ok>(ConnectPacing.Staggered.of(ConnectPacing.Staggered.MIN)).pacing.attemptDelay,
        )
        assertEquals(
            ConnectPacing.Staggered.MAX,
            assertIs<ConnectPacing.Staggered.Made.Ok>(ConnectPacing.Staggered.of(ConnectPacing.Staggered.MAX)).pacing.attemptDelay,
        )
        assertSame(ConnectPacing.Staggered.RECOMMENDED, ConnectPacing.Staggered.RECOMMENDED)
    }
}

private val DIALED = Dialed.Target(Dial("example.test", 443))
