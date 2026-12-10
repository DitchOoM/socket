package com.ditchoom.webtransport

import com.ditchoom.http.h3.webtransport.WebTransportConnect
import com.ditchoom.http.h3.webtransport.WebTransportRefusal
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** http3 refuses WebTransport in this release; the native provider raises that refusal as its neutral failure. */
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
