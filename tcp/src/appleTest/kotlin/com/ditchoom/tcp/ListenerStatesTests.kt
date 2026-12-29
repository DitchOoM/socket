@file:OptIn(ExperimentalForeignApi::class, ExperimentalCoroutinesApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.tcp

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeDns
import com.ditchoom.tcp.nwhelpers.SocketErrorTypePosix
import com.ditchoom.tcp.nwhelpers.SocketErrorTypeTls
import com.ditchoom.testkit.virtualClocks
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import platform.posix.EACCES
import platform.posix.EADDRINUSE
import platform.posix.EADDRNOTAVAIL
import platform.posix.EAFNOSUPPORT
import platform.posix.EHOSTUNREACH
import platform.posix.EINVAL
import platform.posix.EMFILE
import platform.posix.ENETDOWN
import platform.posix.ENETUNREACH
import platform.posix.ENFILE
import platform.posix.ENOBUFS
import platform.posix.ENOMEM
import platform.posix.EPERM
import platform.posix.EPROTONOSUPPORT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What the states of a listener mean to the bind that waits for it: every one that can be a listener's last word ends the wait. */
class ListenerStatesTests {
    private val portHeld = NwSaid(SocketErrorTypePosix, EADDRINUSE, "Address already in use")
    private val networkDown = NwSaid(SocketErrorTypePosix, ENETDOWN, "Network is down")

    /** `kDNSServiceErr_ServiceNotRunning`. */
    private val nameServiceSilent = NwSaid(SocketErrorTypeDns, -65563, "ServiceNotRunning")

    private fun said(
        vararg states: NwListenerState,
        with: NwSaid = portHeld,
    ): List<ListenerSays> =
        ListenerStates().let { listener ->
            states.map { state ->
                listener.on(state, with).also {
                    if (it ==
                        ListenerSays.Started
                    ) {
                        listener.startWasTold()
                    }
                }
            }
        }

    @Test
    fun aWaitThatCannotPassRefusesTheBindInsteadOfHoldingIt() {
        assertEquals(listOf(ListenerSays.Nothing, ListenerSays.Refused), said(NwListenerState.Invalid, NwListenerState.Waiting))
        // The bind cancels it, and what comes after is of no start.
        assertEquals(
            listOf(ListenerSays.Refused, ListenerSays.Nothing),
            said(NwListenerState.Waiting, NwListenerState.Cancelled),
        )
    }

    @Test
    fun everyStateButInvalidEndsTheStart() {
        for (state in NwListenerState.entries - NwListenerState.Invalid - NwListenerState.Ready) {
            assertEquals(listOf(ListenerSays.Refused), said(state), "$state")
        }
        assertEquals(listOf(ListenerSays.Started), said(NwListenerState.Ready))
    }

    @Test
    fun aWaitThatMayPassGoesOnAndTheListenerListens() {
        for (why in listOf(nameServiceSilent, networkDown, NwSaid.Nothing)) {
            assertEquals(
                listOf(ListenerSays.Nothing, ListenerSays.Nothing, ListenerSays.Started),
                said(NwListenerState.Waiting, NwListenerState.Waiting, NwListenerState.Ready, with = why),
                why.words,
            )
        }
    }

    @Test
    fun onlyAMissingNetworkMayPass() {
        val passing = listOf(ENETDOWN, ENETUNREACH, EHOSTUNREACH)
        assertEquals(passing.map { NwSaid.Wait.MayPass }, passing.map { NwSaid(SocketErrorTypePosix, it, "$it").wait })
        assertEquals(NwSaid.Wait.MayPass, nameServiceSilent.wait)
        val forGood =
            listOf(EADDRINUSE, EADDRNOTAVAIL, EACCES, EAFNOSUPPORT, EINVAL, EPERM, EMFILE, ENFILE, ENOBUFS, ENOMEM, EPROTONOSUPPORT)
        assertEquals(forGood.map { NwSaid.Wait.ForGood }, forGood.map { NwSaid(SocketErrorTypePosix, it, "$it").wait })
        assertEquals(NwSaid.Wait.ForGood, NwSaid(SocketErrorTypeTls, -9808, "TLS").wait)
        assertEquals(NwSaid.Wait.ForGood, NwSaid(99, 1, "a domain of a later system").wait)
    }

    /** The network comes a while later, and the bind that waited meanwhile listens. */
    @Test
    fun aBindWaitsForTheNetwork() =
        runTest {
            val told = mutableListOf<ListenerSays>()
            val start = ListenerStart(testScheduler.virtualClocks().monotonic, LIMIT) { told += it }
            val bind = async(start = CoroutineStart.UNDISPATCHED) { start.await { start.on(NwListenerState.Waiting, networkDown) } }
            advanceTimeBy(LIMIT - 1.milliseconds)
            assertFalse(bind.isCompleted, "the bind was ended before its limit")
            start.on(NwListenerState.Ready, NwSaid.Nothing)
            assertEquals<ListenerStarted>(ListenerStarted.Listening, bind.await())
            assertEquals(listOf(ListenerSays.Started), told)
        }

    /** A caller who chose no limit has none: the bind goes on for as long as the network is away, and a cancel ends it. */
    @Test
    fun aBindWithoutALimitWaitsUntilItIsCancelled() =
        runTest {
            val start = ListenerStart(testScheduler.virtualClocks().monotonic, Duration.INFINITE) { }
            val bind = async(start = CoroutineStart.UNDISPATCHED) { start.await { start.on(NwListenerState.Waiting, networkDown) } }
            advanceTimeBy(365.days)
            assertFalse(bind.isCompleted)
            bind.cancelAndJoin()
            assertTrue(bind.isCancelled)
        }

    /** No network comes: the bind ends at its limit with the reason of the last wait, and a `ready` that comes later starts nothing. */
    @Test
    fun aWaitThatNeverPassesEndsAtTheLimitWithItsReason() =
        runTest {
            val told = mutableListOf<ListenerSays>()
            val start = ListenerStart(testScheduler.virtualClocks().monotonic, LIMIT) { told += it }
            val ended =
                start.await {
                    start.on(NwListenerState.Waiting, networkDown)
                    start.on(NwListenerState.Waiting, nameServiceSilent)
                }
            assertSame(nameServiceSilent, assertIs<ListenerStarted.Refused>(ended).why)
            assertEquals(LIMIT.inWholeMilliseconds, currentTime)
            start.on(NwListenerState.Ready, NwSaid.Nothing)
            assertEquals(emptyList(), told)
        }

    @Test
    fun aWaitThatCannotPassEndsTheBindAtOnceAlsoAfterOneThatMight() =
        runTest {
            val start = ListenerStart(testScheduler.virtualClocks().monotonic, LIMIT) { }
            val ended =
                start.await {
                    start.on(NwListenerState.Waiting, nameServiceSilent)
                    start.on(NwListenerState.Waiting, portHeld)
                }
            assertSame(portHeld, assertIs<ListenerStarted.Refused>(ended).why)
            assertEquals(0L, currentTime)
        }

    @Test
    fun aListenerThatListenedEndsWhenItFailsAndNotWhileItWaits() {
        assertEquals(
            listOf(ListenerSays.Started, ListenerSays.Nothing, ListenerSays.Nothing, ListenerSays.Ended),
            said(NwListenerState.Ready, NwListenerState.Waiting, NwListenerState.Ready, NwListenerState.Failed),
        )
    }

    @Test
    fun theNumbersAreNetworkFrameworks() {
        assertEquals(
            listOf(
                platform.Network.nw_listener_state_invalid,
                platform.Network.nw_listener_state_waiting,
                platform.Network.nw_listener_state_ready,
                platform.Network.nw_listener_state_failed,
                platform.Network.nw_listener_state_cancelled,
            ).map { NwListenerState.of(it.toInt()) },
            NwListenerState.entries.toList(),
        )
        assertEquals(NwListenerState.Invalid, NwListenerState.of(99))
    }

    private companion object {
        val LIMIT = 15.seconds
    }
}
