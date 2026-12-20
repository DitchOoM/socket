package com.ditchoom.quic.quiche

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.hostOsSockAddrLayout
import org.junit.runner.RunWith

/** Android (quiche JNI) member of [StreamPriorityTestSuite]. */
@RunWith(AndroidJUnit4::class)
class AndroidStreamPriorityTests : StreamPriorityTestSuite() {
    override fun simEnv(): MigrationSimEnv =
        MigrationSimEnv(
            api = loadQuicheApi(),
            certChainPath = AndroidTestCerts.tlsConfig.certChainPath,
            privKeyPath = AndroidTestCerts.tlsConfig.privKeyPath,
            codec = SocketAddressCodec(hostOsSockAddrLayout()),
            draws = SimDraws.Unseedable,
        )
}
