package com.ditchoom.quic.quiche

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.hostOsSockAddrLayout
import org.junit.runner.RunWith

/** Android (quiche JNI) member of [ActivePathProbesTestSuite]: the JNI shim Android ships, on each ABI. */
@RunWith(AndroidJUnit4::class)
class AndroidActivePathProbesTests : ActivePathProbesTestSuite() {
    override fun simEnv(): MigrationSimEnv =
        MigrationSimEnv(
            api = loadQuicheApi(),
            certChainPath = AndroidTestCerts.path("cert.crt"),
            privKeyPath = AndroidTestCerts.path("cert.key"),
            codec = SocketAddressCodec(hostOsSockAddrLayout()),
            draws = SimDraws.Unseedable,
        )
}
