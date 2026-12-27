package com.ditchoom.quic.quiche

import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.appleSockAddrLayout

/** Apple Kotlin/Native (cinterop) member of [StreamPriorityTestSuite]. */
class AppleStreamPriorityTests : StreamPriorityTestSuite() {
    override fun simEnv(): MigrationSimEnv =
        MigrationSimEnv(
            api = CinteropQuicheApi,
            certChainPath = AppleTestCerts.path("cert.crt"),
            privKeyPath = AppleTestCerts.path("cert.key"),
            codec = SocketAddressCodec(appleSockAddrLayout),
            draws = SimDraws.Unseedable,
        )
}
