@file:OptIn(InternalDatagramLoopApi::class, ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.TransportConfig

internal class JdkSharedLoopTests : SharedLoopContract() {
    override val engine = JdkDatagramEngine(linkTestFactory)
    override val clock = TransportConfig.Default.clocks.monotonic

    override fun hearOnThisThread(
        mine: Throwable,
        heard: () -> Unit,
    ) = hearOnThisJvmThread(mine, heard)
}

/** Every report but [mine] still goes where it went. */
internal fun hearOnThisJvmThread(
    mine: Throwable,
    heard: () -> Unit,
): Reports {
    val thread = Thread.currentThread()
    val before = thread.uncaughtExceptionHandler
    thread.uncaughtExceptionHandler =
        Thread.UncaughtExceptionHandler { on, failure ->
            if (failure === mine) heard() else before?.uncaughtException(on, failure)
        }
    return Reports.Heard
}

internal class JdkLoopPollerTests : LoopPollerContract() {
    override val engine = JdkDatagramEngine(linkTestFactory)
}

internal class JdkLoopsCloseTests : LoopsCloseContract() {
    override fun engineOver(factory: BufferFactory) = JdkDatagramEngine(factory)
}
