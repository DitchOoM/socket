package com.ditchoom.quic.quiche.replay

import com.ditchoom.quic.quiche.CinteropQuicheApi
import com.ditchoom.quic.quiche.MigrationSimEnv
import com.ditchoom.quic.quiche.SimDraws
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.linuxSockAddrLayout
import platform.posix.F_OK
import platform.posix.access

/** Linux K/Native member of [CaptureReplayTestSuite], against Linux's quiche cinterop build. */
class LinuxCaptureReplayTests : CaptureReplayTestSuite() {
    /** [name] under the module's `testcerts`, from the module directory or from the repository root. */
    private fun certPath(name: String): String =
        listOf("testcerts/$name", "quic-quiche/testcerts/$name")
            .filter { access(it, F_OK) == 0 }
            .take(1)
            .fold("testcerts/$name") { _, found -> found }

    override fun simEnv(): MigrationSimEnv =
        MigrationSimEnv(
            api = CinteropQuicheApi,
            certChainPath = certPath("cert.crt"),
            privKeyPath = certPath("cert.key"),
            codec = SocketAddressCodec(linuxSockAddrLayout),
            draws = SimDraws.Unseedable,
        )
}
