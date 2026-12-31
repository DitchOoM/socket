@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Port
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.InternalSocketApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * Edge case F3 (os-edge-case-catalogue 17): macOS lets a normal user listen on every address at a port below 1024 and refuses a
 * specific address there (xnu `in_pcbbind` asks for privilege only for a specific address). A listener on every address must
 * therefore bind, and an own probe of `127.0.0.1` at the same port must not turn that into a permission refusal.
 */
class PrivilegedPortTests {
    @Test
    fun aListenerOnEveryAddressBelow1024BindsWhereTheHostAllowsIt() =
        runTestNoTimeSkipping {
            if (!tcpAvailable()) return@runTestNoTimeSkipping
            if (!hostLetsAnyoneListenBelow1024OnEveryAddress) {
                recordSkip(
                    PrivilegedPortTests::class,
                    SkipReason.TransportUnavailable("this host asks privilege for a listener on a port below 1024"),
                    gate = SkipGate.HostCannotProvideIt("listening below 1024 without privilege"),
                )
                return@runTestNoTimeSkipping
            }
            val listener =
                TcpListener
                    .bind(
                        BindTo.anyAddress(Port(LOW_PORT)),
                        ServerTls.Plaintext,
                    ).orReturn { fail("not bound at $LOW_PORT: $it") }
            try {
                assertEquals(LOW_PORT, listener.port.number)
            } finally {
                listener.stopAccepting()
            }
        }

    private companion object {
        const val LOW_PORT = 987
    }
}
