@file:OptIn(com.ditchoom.transport.InternalSocketApi::class)

package com.ditchoom.tcp.planted

import com.ditchoom.tcp.harness.SilentPeer
import com.ditchoom.tcp.TcpConfig
import com.ditchoom.tcp.TcpOptions
import com.ditchoom.tcp.connect
import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.fail

class PlantedEvidenceTests {
    @Test
    fun plantedTcpFailureWithConnections() {
        runBlocking {
            val peer = SilentPeer.start(TransportConfig.Default.leaked())
            peer.close()
        }
        fail("planted: a failing tcp test")
    }
}
