package com.ditchoom.socket.quic.core.edge

import android.content.Context
import android.net.ConnectivityManager
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.socket.NetworkMonitor
import com.ditchoom.socket.RadioNetworkRequest
import com.ditchoom.socket.RadioNetworkState
import com.ditchoom.socket.RadioRequestRefusal
import com.ditchoom.socket.installAndroidApplicationContext
import com.ditchoom.socket.quic.PinnedRadioUnavailable
import com.ditchoom.socket.quic.core.ready.NetStack
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.quic.core.udp.PinHandle
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.transport.NetworkId
import com.ditchoom.socket.transport.NetworkKind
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
            assertEquals(PinnedRadioUnavailable.NotAttached(50.milliseconds), answer.reason)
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
                val reason = assertIs<RadioAnswer.Unavailable>(request.answer(WAIT)).reason
                when (refusal) {
                    is RadioRequestRefusal.MissingPermission, is RadioRequestRefusal.TooManyRequests ->
                        assertIs<PinnedRadioUnavailable.NotPermitted>(reason, "$refusal")
                    is RadioRequestRefusal.NoApplicationContext -> assertSame(PinnedRadioUnavailable.NoPlatformContext, reason)
                }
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
            when (testNetStack) {
                is NetStack.Jdk -> assertIs<PinHandle.Channel>(attached.pin.handle)
                is NetStack.Native -> assertEquals(network.networkHandle, assertIs<PinHandle.NetworkHandle>(attached.pin.handle).handle)
            }
            assertSame(RadioNow.Attached, attached.states.first())
            request.release()
            withTimeout(WAIT) { attached.states.first { it == RadioNow.Lost } }
            assertSame(RadioNetworkState.Closed, platform.state.value)
        }

    private companion object {
        val WAIT = 10.seconds
    }
}
