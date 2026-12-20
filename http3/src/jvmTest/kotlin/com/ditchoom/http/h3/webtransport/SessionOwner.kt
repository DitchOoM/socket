@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.webtransport.WebTransportStream
import com.ditchoom.io.StreamOpen
import com.ditchoom.webtransport.WebTransportSession

import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.Quiche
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
        quicOptions: QuicOptions,
    ): WebTransportSession =
        owner
            .connectWebTransport(
                Quiche,
                com.ditchoom.http.Url
                    .Https(url),
                quicOptions = quicOptions,
            ).getOrElse { fail("no session to $url: $it") }

    suspend fun end() {
        owner.shutdown(Shutdown.Immediate)
        scope.cancel()
    }
}

/** The bidirectional stream this session opened, or the test fails with why none was. */
internal suspend fun WebTransportSession.openBidiStream(): WebTransportStream =
    when (val opened = open()) {
        is StreamOpen.Opened -> opened.stream
        is StreamOpen.NotOpened -> fail("no stream: $opened")
    }
