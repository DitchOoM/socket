@file:OptIn(InternalDatagramLoopApi::class, ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.udp

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig

internal class JdkSharedLoopTests : SharedLoopContract() {
    override val engine = JdkDatagramEngine(linkTestFactory)
    override val clock = TransportConfig.Default.clocks.monotonic
}
