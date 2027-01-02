@file:OptIn(ExperimentalDatagramApi::class, ExperimentalForeignApi::class)

package com.ditchoom.udp

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.DescriptorTable
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.outcome.End
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossCause
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.datagram.close
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import platform.Foundation.NSData
import platform.Network.nw_connection_t
import platform.posix.EADDRINUSE
import platform.posix.EMFILE
import platform.posix.ENETDOWN
import platform.posix.ENFILE
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A connected channel ends every call that waits on its connection, in whatever order Network.framework says what: each order is played on a
 * [Wire] that answers only what the test has it answer.
 */
class NwUdpConnectionEndTests {
    @Test
    fun aFailedConnectionEndsTheReceiveThatWaitsAndIsCancelled() =
        played {
            val waiting = receiving()
            first.says(NW_STATE_FAILED)
            assertClosed(waiting)
            assertFalse(channel.isOpen)
            assertEquals(1, first.cancels)
            first.says(NW_STATE_CANCELLED)
            assertTrue(channel.gone.isGone)
            channel.close()
            assertEquals(1, first.cancels, "it is cancelled once")
        }

    @Test
    fun anAnswerThatComesAfterTheEndChangesNothing() =
        played {
            val waiting = receiving()
            val late = first.asked.single()
            channel.close()
            assertClosed(waiting)
            late.content()
            assertClosed(receiving())
        }

    @Test
    fun aFailureTheConnectHeardEndsTheChannel() =
        played {
            failed.complete(Unit)
            assertFalse(channel.isOpen)
            assertClosed(receiving())
            assertEquals(1, first.cancels)
        }

    @Test
    fun aPathThatIsGoneEndsNothing() =
        played {
            val waiting = receiving()
            first.says(NW_STATE_WAITING)
            yield()
            assertFalse(waiting.isCompleted)
            assertTrue(channel.isOpen)
            channel.close()
            assertClosed(waiting)
        }

    @Test
    fun aPathThatHasNoNetworkEndsNothing() =
        played {
            val waiting = receiving()
            first.says(NW_STATE_WAITING, pathStatus = NW_PATH_UNSATISFIED)
            yield()
            assertFalse(waiting.isCompleted)
            assertTrue(channel.isOpen)
            channel.close()
            assertClosed(waiting)
        }

    /** The replacement waits for a socket the process has no descriptor for: nothing frees one, so the channel ends, and an app can tell this end from any other. */
    @Test
    fun aReplacementThatWaitsForNoDescriptorIsTheEndThatSaysSo() =
        played {
            replaceNow()
            val waiting = receiving()
            first.says(NW_STATE_CANCELLED)
            first.next.says(NW_STATE_WAITING, NW_ERROR_DOMAIN_POSIX, EMFILE)
            yield()
            assertTrue(waiting.isCompleted, "the receive still waits")
            assertNoDescriptor(DescriptorTable.Process, waiting.await())
            assertFalse(channel.isOpen)
            assertEquals(1, first.next.cancels)
            val after = receiving()
            yield()
            assertTrue(after.isCompleted)
            assertNoDescriptor(DescriptorTable.Process, after.await())
        }

    @Test
    fun aFileTableThatIsFullEndsTheChannelToo() =
        played {
            val waiting = receiving()
            first.says(NW_STATE_WAITING, NW_ERROR_DOMAIN_POSIX, ENFILE)
            yield()
            assertTrue(waiting.isCompleted, "the receive still waits")
            assertNoDescriptor(DescriptorTable.System, waiting.await())
        }

    /** The system failed the connection and nobody here closed it: the end says so, with its code, and says it again. */
    @Test
    fun aConnectionThatFailedIsLostAndNotClosedByUs() =
        played {
            val waiting = receiving()
            first.says(NW_STATE_FAILED, NW_ERROR_DOMAIN_POSIX, ENETDOWN)
            yield()
            assertTrue(waiting.isCompleted, "the receive still waits")
            for (answer in listOf(waiting.await(), receiving().await())) {
                val cause = assertIs<LossCause.Failed>(assertIs<End.Lost>(assertIs<CopiedReceive.Closed>(answer).end).cause)
                assertEquals(IoFault.CallRejected(SocketOperation.Read, PlatformCode.Errno(ENETDOWN)), cause.failure)
            }
        }

    /** Network.framework speaks on its own queue, so the connection can fail while the channel is still being made. */
    @Test
    fun aConnectionThatFailsWhileItsChannelIsMadeIsLostToo() =
        runBlocking {
            val wire = Wire()
            wire.whenHeard = { wire.says(NW_STATE_FAILED, NW_ERROR_DOMAIN_POSIX, ENETDOWN) }
            val channel = Play(this, wire).channel
            assertFalse(channel.isOpen)
            assertIs<End.Lost>(assertIs<CopiedReceive.Closed>(channel.receiveCopied()).end)
            channel.close()
        }

    @Test
    fun aCloseBeforeTheReplacementIsStartedEndsAtTheOldOnesCancel() =
        played {
            replaceNow()
            val waiting = receiving()
            channel.close()
            assertClosed(waiting)
            first.says(NW_STATE_CANCELLED)
            assertTrue(channel.gone.isGone, "no connection is left")
            assertEquals(0, first.next.starts, "a replacement nobody needs is not started")
        }

    @Test
    fun aCloseDuringTheStartOfTheReplacementCancelsIt() =
        played {
            replaceNow()
            first.next.whenStarted = channel::close
            first.says(NW_STATE_CANCELLED)
            assertEquals(1, first.next.cancels)
            assertFalse(channel.gone.isGone)
            first.next.says(NW_STATE_CANCELLED)
            assertTrue(channel.gone.isGone)
        }

    @Test
    fun aReplacementThatFailsEndsTheReceiveThatWaits() =
        played {
            replaceNow()
            val waiting = receiving()
            first.says(NW_STATE_CANCELLED)
            first.next.says(NW_STATE_FAILED)
            assertClosed(waiting)
            assertEquals(1, first.next.cancels)
        }

    @Test
    fun aPortThatStaysInUseWithNoOtherConnectionToBeHadIsTheEnd() =
        played {
            replaceNow()
            val waiting = receiving()
            first.says(NW_STATE_CANCELLED)
            val next = first.next
            next.replacements = false
            repeat(6) { next.says(NW_STATE_WAITING, NW_ERROR_DOMAIN_POSIX, EADDRINUSE) }
            assertClosed(waiting)
            assertEquals(1, next.cancels)
        }

    /** The one that takes any port is refused for its port as well: Network.framework leaves it waiting, and it is not asked to try again. */
    @Test
    fun anyPortThatIsInUseTooIsTheEnd() =
        played {
            replaceNow()
            val waiting = receiving()
            first.says(NW_STATE_CANCELLED)
            val samePort = first.next
            repeat(6) { samePort.says(NW_STATE_WAITING, NW_ERROR_DOMAIN_POSIX, EADDRINUSE) }
            samePort.says(NW_STATE_CANCELLED)
            val anyPort = samePort.next
            assertEquals(listOf(true, false), listOf(samePort, anyPort).map { it.askedForThePort })
            anyPort.says(NW_STATE_WAITING, NW_ERROR_DOMAIN_POSIX, EADDRINUSE)
            assertClosed(waiting)
            assertFalse(channel.isOpen)
            assertEquals(1, anyPort.cancels)
        }

    /** Two states can be told at once: the port refused once more while its connection is being replaced is no end, any port may be free. */
    @Test
    fun aPortRefusedAgainWhileAnyPortIsBeingAskedForIsNotTheEnd() =
        played {
            replaceNow()
            val waiting = receiving()
            first.says(NW_STATE_CANCELLED)
            val samePort = first.next
            samePort.whenReplaced = { samePort.says(NW_STATE_WAITING, NW_ERROR_DOMAIN_POSIX, EADDRINUSE) }
            repeat(6) { samePort.says(NW_STATE_WAITING, NW_ERROR_DOMAIN_POSIX, EADDRINUSE) }
            assertTrue(channel.isOpen)
            samePort.says(NW_STATE_CANCELLED)
            assertEquals(1, samePort.next.starts)
            channel.close()
            assertClosed(waiting)
        }

    /** It got its port and carried: a port refused later, as when the route moves, is asked for again, like the first one's. */
    @Test
    fun aConnectionThatCarriedFromAnyPortAsksAgainWhenThatPortIsRefusedLater() =
        played {
            replaceNow()
            val waiting = receiving()
            first.says(NW_STATE_CANCELLED)
            val samePort = first.next
            repeat(6) { samePort.says(NW_STATE_WAITING, NW_ERROR_DOMAIN_POSIX, EADDRINUSE) }
            samePort.says(NW_STATE_CANCELLED)
            val anyPort = samePort.next
            anyPort.says(NW_STATE_READY)
            anyPort.says(NW_STATE_WAITING, NW_ERROR_DOMAIN_POSIX, EADDRINUSE)
            assertTrue(channel.isOpen)
            assertEquals(listOf(1_000_000L), anyPort.timers.map { it.nanos })
            channel.close()
            assertClosed(waiting)
        }

    /** A connection that was never started tells nobody that it is over, so nothing of ours may hang on it. */
    @Test
    fun aReplacementThatIsNotStartedHoldsNothingOfOurs() =
        played {
            replaceNow()
            assertEquals(0, first.next.handlers, "not before it is started")
            channel.close()
            first.says(NW_STATE_CANCELLED)
            assertTrue(channel.gone.isGone)
            assertEquals(0, first.next.starts)
            assertEquals(0, first.next.handlers)
        }

    /** What Network.framework gave before the failure is the next receive's; the one after it hears the end. */
    @Test
    fun aDatagramThatCameBeforeTheFailureIsHandedOutBeforeTheEnd() =
        played {
            val waiting = receiving()
            waiting.cancelAndJoin()
            first.asked.single().content()
            first.says(NW_STATE_FAILED)
            assertFalse(channel.isOpen)
            assertIs<CopiedReceive.Received>(receiving().await())
            assertClosed(receiving())
        }

    /**
     * From the answer that has a connection replaced until the replacement begins nobody listens. The first few replacements in a row begin at
     * once; further ones wait, and never longer than [LONGEST_UNARMED].
     */
    @Test
    fun replacementsInARowBeginAtOnceAndAfterAFewWithinEightMilliseconds() =
        played {
            val unarmed = ArrayList<Long>()
            var now = first
            repeat(9) {
                now = replaced(now, unarmed)
            }
            assertEquals(listOf(0L, 0, 0, 1, 2, 4, 8, 8, 8).map { it * 1_000_000 }, unarmed)
            assertEquals(LONGEST_UNARMED, unarmed.max())
            val content = receiving()
            now.asked.last().content()
            assertIs<CopiedReceive.Received>(content.await())
            unarmed.clear()
            replaced(now, unarmed)
            assertEquals(listOf(0L), unarmed, "content was heard: the next one is at once")
            channel.close()
        }

    /** What counts is how many came close together: replacements further apart than that never wait. */
    @Test
    fun replacementsThatAreFarApartNeverWait() =
        played {
            val unarmed = ArrayList<Long>()
            var now = first
            repeat(9) {
                val before = now
                now = replaced(now, unarmed)
                before.timers.filter { it.nanos > LONGEST_UNARMED }.forEach { it.then() }
            }
            assertEquals(List(9) { 0L }, unarmed)
            channel.close()
        }
}

private const val LONGEST_UNARMED = 8_000_000L

private fun played(test: suspend Play.() -> Unit) = runBlocking { Play(this).test() }

private class Play(
    private val scope: CoroutineScope,
    val first: Wire = Wire(),
) {
    val failed = CompletableDeferred<Unit>()
    val channel =
        NwUdpDatagramChannel(
            first,
            failed,
            SocketAddress(IpAddress("127.0.0.1"), Port(9)),
            LocalAddress.Unknown,
            bufferFactory = BufferFactory.deterministic(),
        )

    /** A receive that has asked its connection when this returns. */
    fun receiving(): Deferred<CopiedReceive> = scope.async(start = CoroutineStart.UNDISPATCHED) { channel.receiveCopied() }

    /** The answer is there now, on this one thread: nothing is waited for. */
    suspend fun assertClosed(receive: Deferred<CopiedReceive>) {
        yield()
        assertTrue(receive.isCompleted, "the receive still waits")
        assertIs<CopiedReceive.Closed>(receive.await())
    }

    /** The first connection is given up for another; it has not said yet that it is cancelled. */
    suspend fun replaceNow() {
        val waiting = receiving()
        first.asked.last().nothing()
        assertIs<CopiedReceive.Received>(waiting.await())
    }

    /** [now] is replaced and its replacement started: that one, with what [now] went unheard for in [unarmed]. */
    suspend fun replaced(
        now: Wire,
        unarmed: MutableList<Long>,
    ): Wire {
        val waiting = receiving()
        now.asked.last().nothing()
        if (now.cancels == 0) {
            val pause = now.timers.minBy { it.nanos }
            unarmed += pause.nanos
            pause.then()
        } else {
            unarmed += 0L
        }
        yield()
        assertIs<CopiedReceive.Received>(waiting.await())
        assertEquals(1, now.cancels)
        now.says(NW_STATE_CANCELLED)
        return now.next
    }
}

/** Something a connection was asked to do [nanos] later: the test says when that is. */
private class Timer(
    val nanos: Long,
    val then: () -> Unit,
)

/** One receive the connection was asked for: the test answers it. */
private class Asked(
    private val from: Wire,
    private val sink: NwReceiveSink,
    private val answers: NwWireAnswers,
) {
    fun content() = answers.content(from, sink, NSData())

    fun nothing() = answers.nothing(from, sink)
}

/** One connection the test plays. Like Network.framework's, it says nothing of a cancel before its start by itself. */
private class Wire : NwUdpWire {
    override val connection: nw_connection_t = null
    lateinit var next: Wire
        private set
    var starts = 0
        private set
    var cancels = 0
        private set
    var replacements = true

    /** Whether it was made to have the port of the one before it. */
    var askedForThePort = false
        private set
    var whenStarted: () -> Unit = {}

    /** Runs as soon as somebody hears its state. */
    var whenHeard: () -> Unit = {}

    /** Runs while its replacement is made, before that takes over. */
    var whenReplaced: () -> Unit = {}
    val asked = ArrayList<Asked>()
    val timers = ArrayList<Timer>()
    var handlers = 0
        private set
    private var state = NwStateHandler { _, _, _, _, _ -> }

    fun says(
        code: Int,
        domain: Int = 0,
        errorCode: Int = 0,
        pathStatus: Int = NW_PATH_SATISFIED,
    ) = state.changed(code, domain, errorCode, pathStatus, NW_UNSATISFIED_NO_REASON)

    override fun onState(handler: NwStateHandler) {
        handlers++
        state = handler
        whenHeard()
    }

    override fun onPath(handler: (Long) -> Unit) {
        handlers++
    }

    override fun start() {
        starts++
        whenStarted()
    }

    override fun cancel() {
        cancels++
    }

    override fun tryAgain() = Unit

    override fun receive(
        sink: NwReceiveSink,
        answers: NwWireAnswers,
    ) {
        asked += Asked(this, sink, answers)
    }

    override fun inPlaceOf(keepPort: Boolean): NwReplacement {
        if (!replacements) return NwReplacement.None
        next = Wire().also { it.askedForThePort = keepPort }
        whenReplaced()
        return NwReplacement.Made(next)
    }

    override fun after(
        nanos: Long,
        then: () -> Unit,
    ) {
        timers += Timer(nanos, then)
    }
}

/** The end is of a kind an app can act on, and names whose table was full. */
private fun assertNoDescriptor(
    table: DescriptorTable,
    answer: CopiedReceive,
) {
    val end = assertIs<CopiedReceive.Closed>(answer).end
    assertIs<FailureKind.Busy>(end.kind)
    val cause = assertIs<LossCause.Failed>(assertIs<End.Lost>(end).cause)
    assertEquals(table, assertIs<TransportFailure.Resource.DescriptorsExhausted>(cause.failure).exhaustion.table)
}
