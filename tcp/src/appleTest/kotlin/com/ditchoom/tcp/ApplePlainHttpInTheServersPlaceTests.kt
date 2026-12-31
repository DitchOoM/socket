package com.ditchoom.tcp

import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ApplePlainHttpInTheServersPlaceTests {
    /**
     * Network.framework has one status (-9836) for an answer that is no TLS and for a server's protocol_version alert, so it is told as the
     * alert. A session dials on after it, at the slow pace; nothing says that it was not the server.
     */
    @Test
    fun anAnswerInPlainHttpCannotBeToldFromAnAlert() =
        runTestNoTimeSkipping {
            val unreachable = assertIs<NotOpened>(dialToAPlainLoginPage(TlsConfig.Default))
            assertEquals(TlsAlert(70), assertIs<TlsFault.RefusedByPeer>(unreachable.tlsFault).alert)
            assertEquals<Retry>(Retry.NotAsIs, unreachable.kind.retry)
        }
}
