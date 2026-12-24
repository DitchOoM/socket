@file:OptIn(InternalDatagramLoopApi::class, InternalQnetApi::class, ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime

internal class QnetSharedLoopTests : SharedLoopContract() {
    override val engine = QnetDatagramEngine(qnetCallsOfThisRuntime(), linkTestFactory)
    override val clock = TransportConfig.Default.clocks.monotonic

    override fun hearOnThisThread(
        mine: Throwable,
        heard: () -> Unit,
    ) = hearOnThisJvmThread(mine, heard)
}

internal class QnetLoopPollerTests : LoopPollerContract() {
    override val engine = QnetDatagramEngine(qnetCallsOfThisRuntime(), linkTestFactory)
}

internal class QnetLoopsCloseTests : LoopsCloseContract() {
    override fun engineOver(factory: BufferFactory) = QnetDatagramEngine(qnetCallsOfThisRuntime(), factory)
}
