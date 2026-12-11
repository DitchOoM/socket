package com.ditchoom.quic.quiche.replay

import com.ditchoom.quic.quiche.AppleTestCerts
import com.ditchoom.quic.quiche.CinteropQuicheApi
import com.ditchoom.quic.quiche.MigrationSimEnv
import com.ditchoom.quic.quiche.SimDraws
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.appleSockAddrLayout

/** Apple K/Native member of [CaptureReplayTestSuite], against Apple's quiche cinterop build. */
class AppleCaptureReplayTests : CaptureReplayTestSuite() {
    override fun simEnv(): MigrationSimEnv =
        MigrationSimEnv(
            api = CinteropQuicheApi,
            certChainPath = AppleTestCerts.tlsConfig.certChainPath,
            privKeyPath = AppleTestCerts.tlsConfig.privKeyPath,
            codec = SocketAddressCodec(appleSockAddrLayout),
            draws = SimDraws.Unseedable,
        )
}
