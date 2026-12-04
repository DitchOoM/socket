package com.ditchoom.socket.webtransport

import com.ditchoom.socket.http3.WebTransportConnect
import com.ditchoom.socket.http3.WebTransportRefusal
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** socket-http3 refuses WebTransport in this release; the native provider raises that refusal as its neutral failure. */
class Http3WebTransportRefusalTest {
    @Test
    fun theNativeProviderRaisesHttp3sRefusalAsNotEnabledLocally() =
        recordedBlocking {
            assertEquals(
                WebTransportFailure.NotEnabledLocally,
                WebTransportConnect.Refused(WebTransportRefusal.NotInThisRelease).toNeutralFailure(),
            )
            val raised =
                assertFailsWith<WebTransportException> {
                    webTransportSupport().connect("https://localhost:4433/wt", WebTransportOptions())
                }
            assertEquals(WebTransportFailure.NotEnabledLocally, raised.failure)
        }
}
