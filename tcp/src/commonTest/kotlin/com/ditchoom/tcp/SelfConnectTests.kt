@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import com.ditchoom.testkit.skip.SkipGate
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import kotlin.test.Test
import kotlin.test.assertIs

/**
 * Edge case F9 (os-edge-case-catalogue 9): on Linux a client that dials a dead port on its own machine can be given that same port as
 * its own and connect to itself (TCP simultaneous open): it then reads back what it writes, and the real server cannot bind the port.
 * Go closes it and dials again; this library answers what a dial to a dead port answers: refused. The case needs the client's own port
 * to equal the dialed one, which a host whose ephemeral range holds one port gives at once ([pinnedEphemeralPort]); macOS never
 * connects to itself (its answer is a refusal too, so the test would pass there without the case).
 */
class SelfConnectTests {
    @Test
    fun aDialToADeadPortThatIsTheClientsOwnPortIsRefusedNotConnectedToItself() =
        runTestNoTimeSkipping {
            if (!networkCapabilities().transports.contains(TransportKind.TCP)) return@runTestNoTimeSkipping
            val port = pinnedEphemeralPort()
            if (port == null) {
                recordSkip(
                    SelfConnectTests::class,
                    SkipReason.TransportUnavailable(
                        "the ephemeral range holds more than one port, so the client's own port cannot be forced",
                    ),
                    gate = SkipGate.HostCannotProvideIt("a host whose ephemeral port range is one port"),
                )
                return@runTestNoTimeSkipping
            }
            val why = dialFailure("127.0.0.1", port)
            assertIs<TransportFailure.Connect.Refused>(assertIs<Unreachable>(why, "was $why").why)
        }
}
