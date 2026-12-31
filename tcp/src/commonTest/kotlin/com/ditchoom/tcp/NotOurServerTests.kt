@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Port
import com.ditchoom.buffer.writeText
import com.ditchoom.io.readEach
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionChanged
import com.ditchoom.sansio.SessionClosed
import com.ditchoom.sansio.SessionState
import com.ditchoom.sansio.Sessions
import com.ditchoom.sansio.Want
import com.ditchoom.testkit.net.FakeNetwork
import com.ditchoom.testkit.net.bindTcp
import com.ditchoom.testkit.net.connectTcp
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.network.withNetworkMonitor
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * A server whose certificate is not trusted may be the login page of a hotel or a plane, answering in the server's place. A session with a
 * reconnect plan outlives it, sends it nothing, and says why it waits each time; one dial ends at once.
 */
class NotOurServerTests {
    /** Says `hello` at the start of every link. */
    private object Greets : MachineFactory {
        override fun machine(
            session: Session,
            link: LinkAttempt,
        ): Machine =
            object : Machine {
                private var owed = "hello"

                override fun onBytes(
                    input: Inlet,
                    mark: Mark,
                    now: Nanos,
                ): Want = Want.More

                override fun onFlush(
                    out: Outlet,
                    now: Nanos,
                ): Next {
                    if (owed.isNotEmpty()) out.buffer().writeText(owed)
                    owed = ""
                    return Next.Idle
                }

                override fun onEnd(
                    end: Failure,
                    now: Nanos,
                ) = Unit
            }

        override fun verdict(end: Failure): Failure = end
    }

    /** A server on the test's network behind a login page until [signIn], and one session to it. */
    private class World(
        private val test: TestScope,
        plan: Reconnect,
    ) {
        val net = FakeNetwork(test)
        val heard = StringBuilder()
        val told = ArrayList<SessionChanged>()
        private val config =
            net
                .config()
                .withNetworkMonitor { net.monitor }
                .observe(Sessions.Info, Observer { if (it is SessionChanged) told += it })
        val session = Session(Greets, Limits.Default, plan)
        val run: Deferred<SessionClosed>

        init {
            net.host(HOST) {
                launch {
                    net.bindTcp(BindTo.anyAddress(Port(PORT)), ServerTls.Plaintext, config = net.config()) {
                        serve { readEach { heard.append(readString()) } }
                    }
                }
            }
            net.untrusted(HOST)
            run =
                test.backgroundScope.async {
                    session.runOn(
                        TcpConnection.transport(Dial(HOST, PORT), ClientTls.Plaintext, TcpOptions.Default, config, Reach.Through(net)),
                    )
                }
            test.runCurrent()
        }

        fun signIn() = net.restore(HOST)

        val waits: List<SessionChanged> get() = told.filter { it.state is SessionState.Waiting }

        /** Every wait so far said that the server was not trusted, as a problem. */
        fun assertToldEachTime() {
            assertEquals(net.dials(HOST), waits.size, "one wait for each dial")
            for (wait in waits) {
                assertEquals(Level.Problem, wait.level, "$wait")
                assertIs<Untrusted>(assertIs<SessionState.Waiting>(wait.state).last)
            }
        }
    }

    @Test
    fun aSessionOutlivesALoginPageOfTenMinutes() =
        runTest {
            val world = World(this, Reconnect.Default)
            advanceTimeBy(10.minutes)
            runCurrent()
            val dialed = world.net.dials(HOST)
            assertTrue(dialed in 3..5, "$dialed dials in ten minutes")
            assertEquals("", world.heard.toString(), "nothing was sent to a server that was not trusted")
            world.assertToldEachTime()
            assertTrue(world.run.isActive)

            world.signIn()
            // No network change is told: the plan's own time comes, 10 minutes at the latest.
            advanceTimeBy(10.minutes)
            runCurrent()
            assertEquals(dialed + 1, world.net.dials(HOST))
            assertEquals("hello", world.heard.toString())
            assertIs<SessionState.Live>(world.told.last().state)
            world.session.close(1.seconds, EndCode.None)
        }

    @Test
    fun anotherNetworkIsTriedAtOnce() =
        runTest {
            val world = World(this, Reconnect.Default)
            advanceTimeBy(10.minutes)
            runCurrent()
            world.signIn()
            world.net.changeNetwork()
            advanceTimeBy(1.seconds)
            runCurrent()
            assertEquals("hello", world.heard.toString())
            world.session.close(1.seconds, EndCode.None)
        }

    /** What a server with a broken certificate costs for ever: 5 to 10 minutes between two dials, and a problem told for each. */
    @Test
    fun aServerThatIsNeverTrustedCostsAtMostTwelveDialsAnHour() =
        runTest {
            val world = World(this, Reconnect.Default)
            advanceTimeBy(1.hours)
            runCurrent()
            var before = world.net.dials(HOST)
            assertTrue(before <= 15, "$before dials in the first hour")
            repeat(23) { hour ->
                advanceTimeBy(1.hours)
                runCurrent()
                val inTheHour = world.net.dials(HOST) - before
                before += inTheHour
                assertTrue(inTheHour in 6..12, "$inTheHour dials in hour ${hour + 2}")
            }
            assertEquals("", world.heard.toString())
            world.assertToldEachTime()
            assertTrue(world.run.isActive, "never given up")
        }

    /** The old behaviour, for an app that wants it: a plan of its own that gives up on [Untrusted]. */
    @Test
    fun aPlanThatGivesUpOnAnUntrustedServerEndsTheSessionAtOnce() =
        runTest {
            val plan =
                Reconnect.with { end, attempt, now ->
                    if (end is Untrusted) ReconnectDecision.GiveUp else Reconnect.Exponential.decide(end, attempt, now)
                }
            val world = World(this, plan)
            assertIs<Untrusted>(world.run.await().last)
            runCurrent()
            assertEquals(1, world.net.dials(HOST))
            assertEquals(0L, testScheduler.currentTime)
            assertEquals(Level.Problem, world.told.last().level)
        }

    @Test
    fun oneDialEndsAtOnce() =
        runTest {
            val world = World(this, Reconnect.Never)
            assertIs<Untrusted>(world.run.await().last)
            val dialed = world.net.dials(HOST)
            assertEquals(1, dialed)
            assertIs<Untrusted>(
                world.net
                    .connectTcp(Dial(HOST, PORT), ClientTls.Plaintext, config = world.net.config()) {
                    }.fold({ error("connected") }, { it }),
            )
            assertEquals(dialed + 1, world.net.dials(HOST))
            assertEquals(0L, testScheduler.currentTime)
        }

    private companion object {
        const val HOST = "chat.test"
        const val PORT = 7000
    }
}
