@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.EndpointDid
import com.ditchoom.http.h3.FakeSend
import com.ditchoom.quic.QuicStreamId
import kotlinx.coroutines.CompletableDeferred
import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import org.jetbrains.lincheck.datastructures.Validate
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A session's stream set is shared lock-free by the routing handlers that take streams into it, the openers on any
 * thread, and whoever ends the session. The claim, model checked: **the session's end reaches every stream exactly once**.
 * A stream taken in while the end runs is reset by the end or, finding the set closed, by its taker; never by neither,
 * never by both. [CheckThenAddStreamSetLincheckTest] is the set written as a flag and a list, and MUST fail.
 */
class WebTransportStreamSetLincheckTest {
    private val session = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
    private val streams = AtomicReference<List<ConnectStreamPeer>>(emptyList())

    @Operation
    fun adopt(): String {
        val peer = ConnectStreamPeer()
        streams.update { it + peer }
        return when (session.streams.adopt(RawStream.SendOnly(FakeSend(3, peer)))) {
            is StreamAdoption.Adopted -> "adopted"
            is StreamAdoption.SessionEnded -> "ended"
        }
    }

    @Operation
    fun end(): String =
        when (session.settle(WebTransportSessionEnd.ByLocal(WebTransportClose.Clean))) {
            Settled.Won -> "won"
            is Settled.Lost -> "lost"
        }

    @Validate
    fun anEndedSessionResetEveryStreamOnce() {
        if (session.state() !is SessionState.Ended) return
        for (peer in streams.load()) {
            val resets = peer.did.count { it == EndpointDid.Reset(com.ditchoom.http.h3.webtransport.WebTransportWire.WT_SESSION_GONE) }
            check(resets == 1) { "a stream of an ended session was reset $resets times" }
        }
    }

    @Test
    fun theEndReachesEveryStreamExactlyOnce() {
        ModelCheckingOptions()
            .addCustomScenario {
                parallel {
                    thread { actor(WebTransportStreamSetLincheckTest::adopt) }
                    thread { actor(WebTransportStreamSetLincheckTest::end) }
                }
            }.threads(2)
            .actorsPerThread(2)
            .iterations(50)
            .invocationsPerIteration(500)
            .check(this::class)
    }
}

/**
 * The stream set as a closed flag beside a list: read the flag, then add. Sequentially correct; an end that sets the flag
 * and resets the list between the read and the add misses the stream. This arm MUST fail.
 */
class CheckThenAddStreamSetLincheckTest {
    private val closed = AtomicInt(0)
    private val live = AtomicReference<List<AtomicInt>>(emptyList())
    private val all = AtomicReference<List<AtomicInt>>(emptyList())

    @Operation
    fun adopt() {
        val resets = AtomicInt(0)
        all.update { it + resets }
        if (closed.load() == 1) {
            resets.addAndFetch(1)
        } else {
            live.update { it + resets }
        }
    }

    @Operation
    fun end() {
        if (closed.exchange(1) == 1) return
        live.load().forEach { it.addAndFetch(1) }
    }

    @Validate
    fun anEndedSessionResetEveryStreamOnce() {
        if (closed.load() == 0) return
        all.load().forEach { check(it.load() == 1) { "a stream was reset ${it.load()} times" } }
    }

    @Test
    fun theFlagAndListMissAStream() {
        assertFailsWith<LincheckAssertionError> {
            ModelCheckingOptions()
                .addCustomScenario {
                    parallel {
                        thread { actor(CheckThenAddStreamSetLincheckTest::adopt) }
                        thread { actor(CheckThenAddStreamSetLincheckTest::end) }
                    }
                }.threads(2)
                .actorsPerThread(2)
                .iterations(100)
                .invocationsPerIteration(1000)
                .check(this::class)
        }
    }
}

/**
 * A held stream waits on the table's change signal, taken before it looks, so a change made between its look and its
 * wait still wakes it: **no lost wakeup**. Model checked against an admit racing the look; [LookThenWatchLincheckTest]
 * takes the signal after looking and MUST fail.
 */
class WebTransportHoldWakeupLincheckTest {
    private val sessions = testSessions()
    private val waited = AtomicReference<Waited>(Waited.Nothing)

    private sealed interface Waited {
        data object Nothing : Waited

        class On(
            val change: CompletableDeferred<Unit>,
        ) : Waited
    }

    @Operation
    fun look() {
        val change = sessions.watch()
        when (sessions.find(QuicStreamId(0))) {
            SessionLookup.NotFound -> waited.store(Waited.On(change))
            is SessionLookup.Found, is SessionLookup.Gone -> Unit
        }
    }

    @Operation
    fun admit() {
        sessions.admit(QuicStreamId(0))
    }

    @Validate
    fun aStreamThatWaitsForAnAdmittedSessionIsWoken() {
        val now = waited.load()
        if (now is Waited.On && sessions.size == 1) check(now.change.isCompleted) { "a held stream sleeps through its session's admission" }
    }

    @Test
    fun aChangeBetweenTheLookAndTheWaitWakesTheWaiter() {
        ModelCheckingOptions()
            .addCustomScenario {
                parallel {
                    thread { actor(WebTransportHoldWakeupLincheckTest::look) }
                    thread { actor(WebTransportHoldWakeupLincheckTest::admit) }
                }
            }.threads(2)
            .actorsPerThread(1)
            .iterations(50)
            .invocationsPerIteration(500)
            .check(this::class)
    }
}

/** The hold's look as it would be written the other way round: look, then take the signal. This arm MUST fail. */
class LookThenWatchLincheckTest {
    private val sessions = testSessions()
    private val waited = AtomicReference<CompletableDeferred<Unit>>(CompletableDeferred<Unit>().also { it.complete(Unit) })

    @Operation
    fun look() {
        when (sessions.find(QuicStreamId(0))) {
            SessionLookup.NotFound -> waited.store(sessions.watch())
            is SessionLookup.Found, is SessionLookup.Gone -> Unit
        }
    }

    @Operation
    fun admit() {
        sessions.admit(QuicStreamId(0))
    }

    @Validate
    fun aStreamThatWaitsForAnAdmittedSessionIsWoken() {
        if (sessions.size == 1) check(waited.load().isCompleted) { "a held stream sleeps through its session's admission" }
    }

    @Test
    fun takingTheSignalAfterTheLookLosesTheWakeup() {
        assertFailsWith<LincheckAssertionError> {
            ModelCheckingOptions()
                .addCustomScenario {
                    parallel {
                        thread { actor(LookThenWatchLincheckTest::look) }
                        thread { actor(LookThenWatchLincheckTest::admit) }
                    }
                }.threads(2)
                .actorsPerThread(1)
                .iterations(100)
                .invocationsPerIteration(1000)
                .check(this::class)
        }
    }
}

private inline fun <T> AtomicReference<T>.update(next: (T) -> T) {
    while (true) {
        val now = load()
        if (compareAndSet(now, next(now))) return
    }
}
