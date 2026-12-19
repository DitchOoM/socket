package com.ditchoom.webtransport

import com.ditchoom.outcome.getOrElse
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.fail

/** The owner a test's sessions are opened on; [end] ends them, at once, when the test is over. */
internal class SessionOwner {
    private val scope = CoroutineScope(SupervisorJob())
    val owner = ConnectionScope(scope)

    suspend fun connect(
        url: String,
        config: Http3WebTransportConfig,
    ): WebTransportSession =
        owner
            .connectWebTransport(
                com.ditchoom.http.Url
                    .Https(url),
                config,
            ).getOrElse { fail("no session to $url: $it") }

    suspend fun end() {
        owner.shutdown(Shutdown.Immediate)
        scope.cancel()
    }
}
