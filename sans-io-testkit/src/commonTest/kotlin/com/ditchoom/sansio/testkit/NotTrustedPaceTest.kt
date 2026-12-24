package com.ditchoom.sansio.testkit

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Rejected
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionChanged
import com.ditchoom.sansio.SessionState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * When a session dials again while a login page answers in its server's place: how long it waits on its plan, on a hint of its network,
 * and when the app asks. A clock the test holds, no network.
 */
class NotTrustedPaceTest {
    private object LoginPage : Rejected, FailureFacts {
        override val state: FailureFacts.State get() = FailureFacts.State.NeverOpened
        override val cause: FailureFacts.Cause get() = FailureFacts.Cause.Trust
        override val retry: FailureFacts.Retry get() = FailureFacts.Retry.OnNetworkChange
    }

    private object Silent : MachineFactory {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine = Posts(BufferFactory.managed()).machine(session, link)

        override fun verdict(end: Failure): Failure = end
    }

    private val clock = VirtualClock()
    private val transport = VirtualTransport(clock)
    private val lost = End.Lost(LossKind.Other)

    private fun started(plan: Reconnect): Session = Session(Silent, Limits.Default, plan).also { it.startOn(transport) }

    /** The dial under way ends with [end]; how many seconds go by until the next. */
    private fun waitAfter(end: Failure): Int {
        transport.refuse(end)
        var waited = 0
        while (transport.waiting == 0) {
            transport.advance(SECOND)
            waited++
        }
        return waited
    }

    /** An app's plan of its own around the default one, as the documentation shows it. */
    private val wrapped = Reconnect.with { end, attempt, now -> Reconnect.Exponential.decide(end, attempt, now) }

    @Test
    fun aPlanAroundTheDefaultWaitsAsTheDefaultAfterTimeoutsAndThenALoginPage() {
        started(wrapped)
        repeat(10) { waitAfter(lost) }
        val waits = List(4) { waitAfter(LoginPage) }
        assertTrue(waits[0] in 30..61, "the first wait after the login page: $waits s")
        assertTrue(waits[1] in 60..121, "$waits")
        assertTrue(waits[2] in 120..241, "$waits")
        assertTrue(waits[3] in 240..481, "$waits")
        assertTrue(waitAfter(lost) <= 31, "any other end is dialed at its own pace")
        assertTrue(waitAfter(LoginPage) in 30..61, "and the login page is counted from one again")
    }

    @Test
    fun hintsOnTheSameNetworkDialALoginPageEveryFifteenSecondsAtMostAndDoNotHurryThePlan() {
        started(Reconnect.Default)
        repeat(4) { waitAfter(LoginPage) }
        transport.refuse(LoginPage)
        val before = transport.dials
        repeat(600) {
            transport.redial.dialNow()
            transport.advance(SECOND / 10)
            if (transport.waiting > 0) transport.refuse(LoginPage)
        }
        assertTrue(transport.dials - before in 2..5, "${transport.dials - before} dials in a minute of hints")
        transport.advance(15 * SECOND)
        val quiet = transport.dials
        transport.advance(200 * SECOND)
        assertEquals(quiet, transport.dials, "the plan still waits its five to ten minutes")
    }

    /** The app's "try again": the user signed in on the login page, and nothing else tells us. */
    @Test
    fun theAppsAskDialsAtOnceAndTheWaitGoesOnWhereItWas() {
        val session = started(Reconnect.Default)
        repeat(4) { waitAfter(LoginPage) }
        transport.refuse(LoginPage)
        val before = transport.dials
        session.dialNow()
        assertEquals(before + 1, transport.dials, "at once")
        transport.refuse(LoginPage)
        repeat(20) { session.dialNow() }
        assertEquals(before + 1, transport.dials, "not again within the pace")
        transport.advance(15 * SECOND)
        assertEquals(before + 2, transport.dials, "asked once more is dialed once more")
        assertTrue(waitAfter(LoginPage) >= 300, "the plan still waits its five to ten minutes")
    }

    @Test
    fun anAskDuringADialThatFailsIsServedAfterItAndOneWhileALinkIsUpIsNot() {
        val session = started(Reconnect.Default)
        session.dialNow()
        assertEquals(1, transport.dials, "the dial under way stays the only one")
        transport.refuse(LoginPage)
        assertEquals(2, transport.dials, "it may have begun before the user signed in")
        val link = transport.open()
        session.dialNow()
        transport.advance(60 * SECOND)
        link.end(lost)
        assertEquals(2, transport.dials, "nothing was asked for: the plan's time")
        transport.advance(SECOND)
        assertEquals(3, transport.dials)
    }

    /** The system may still say that a login page is in the way when the user has just signed in: the app knows better. */
    @Test
    fun anAskThatWaitsForItsPaceIsNotTakenBackByANetworkThatSaysThereIsNone() {
        val session = started(Reconnect.Default)
        transport.atIdle = { it.offline() }
        transport.refuse(LoginPage)
        session.dialNow()
        assertEquals(2, transport.dials)
        transport.refuse(LoginPage)
        session.dialNow()
        transport.advance(15 * SECOND)
        assertEquals(3, transport.dials)
    }

    /** An app that asks the moment it hears that the session waits is heard, also when a link was up just before. */
    @Test
    fun anAskMadeAsTheWaitIsToldIsServed() {
        val heard = ArrayList<Session>()
        val asks = Observer { e -> if (e is SessionChanged && e.state is SessionState.Waiting) heard.last().dialNow() }
        heard += Session(Silent, Limits.Default, Reconnect.Default, asks, DrainStart { it.drain() })
        heard.last().startOn(transport)
        transport.open().end(lost)
        assertEquals(2, transport.dials)
    }

    @Test
    fun anAskOfASessionThatIsOverDoesNothing() {
        val session = started(Reconnect.Never)
        transport.refuse(lost)
        session.dialNow()
        assertEquals(1, transport.dials)
    }

    @Test
    fun anotherEndKeepsTheUsualHintPace() {
        started(Reconnect.Default)
        transport.refuse(lost)
        transport.redial.dialNow()
        assertEquals(2, transport.dials)
        transport.refuse(lost)
        transport.redial.dialNow()
        transport.advance(SECOND)
        assertTrue(transport.dials >= 3)
    }

    private companion object {
        const val SECOND = 1_000_000_000L
    }
}
