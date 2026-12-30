package com.ditchoom.quic.quiche.core.edge

import android.content.Context
import android.net.ConnectivityManager
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.RadioNetworkRequest
import com.ditchoom.network.RadioNetworkState
import com.ditchoom.network.RadioRequestRefusal
import com.ditchoom.network.installAndroidApplicationContext
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Android's radio source on a device: an unanswered or refused request is the radio's typed unavailability and is let
 * go off the caller's thread; an attached one hands over its network, pinned in the form this runtime's stack pins with,
 * and reports its loss once let go.
 */
class AndroidRadioSourceTests {
    @Test
    fun anUnansweredRequestIsNotAttachedAndIsLetGoOffTheCallersThread() =
        recordedBlocking {
            val closedOn = CompletableDeferred<Thread>()
            val request =
                requestOf(
                    MutableStateFlow(RadioNetworkState.Requesting),
                    { closedOn.complete(Thread.currentThread()) },
                    NetworkKind.Cellular,
                )
            val answer = assertIs<RadioAnswer.Unavailable>(request.answer(50.milliseconds))
            assertEquals(NetworkRefusal.NoneIsHere, answer.why)
            request.release()
            assertNotSame(Thread.currentThread(), withTimeout(WAIT) { closedOn.await() }, "unregistering never runs on the caller")
        }

    @Test
    fun aRefusedRequestIsTypedUnavailable() =
        recordedBlocking {
            val refusals =
                listOf(
                    RadioRequestRefusal.MissingPermission(SecurityException("no CHANGE_NETWORK_STATE")),
                    RadioRequestRefusal.TooManyRequests(RuntimeException("TooManyRequestsException")),
                    RadioRequestRefusal.NoApplicationContext,
                )
            for (refusal in refusals) {
                val request = requestOf(MutableStateFlow(RadioNetworkState.Refused(refusal)), {}, NetworkKind.Wifi)
                val reason = assertIs<RadioAnswer.Unavailable>(request.answer(WAIT)).why
                assertEquals(
                    when (refusal) {
                        is RadioRequestRefusal.MissingPermission, is RadioRequestRefusal.TooManyRequests -> NetworkRefusal.NotPermitted
                        is RadioRequestRefusal.NoApplicationContext -> NetworkRefusal.CannotChoose
                    },
                    reason,
                    "$refusal",
                )
            }
        }

    /** Wi-Fi is attached on an emulator: the request hands over its network, pinned per stack, and loses it once let go. */
    @Test
    fun anAttachedRequestHandsOverItsNetworkPinnedPerStackAndIsLostOnceLetGo() =
        recordedBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
            NetworkMonitor.installAndroidApplicationContext(context)
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (manager.activeNetwork == null) {
                println("SKIPPED-VACUOUS: this device has no network to attach")
                return@recordedBlocking
            }
            val platform = RadioNetworkRequest.open(NetworkKind.Wifi)
            val request = requestOf(platform.state, platform::close, NetworkKind.Wifi)
            val attached = assertIs<RadioAnswer.Attached>(request.answer(WAIT), "an emulator's Wi-Fi attaches")
            val network = assertIs<RadioNetworkState.Attached>(platform.state.value).network
            assertEquals(NetworkId.Link(NetworkKind.Wifi, network.networkHandle), attached.pin.id)
            assertEquals<NetworkPin>(NetworkPin.Handle(network.networkHandle), attached.pin.pin)
            assertEquals(attached.pin.id, assertIs<RadioNow.Attached>(attached.states.first()).pin.id)
            request.release()
            withTimeout(WAIT) { attached.states.first { it == RadioNow.Lost } }
            assertSame(RadioNetworkState.Closed, platform.state.value)
        }

    private companion object {
        val WAIT = 10.seconds
    }
}
