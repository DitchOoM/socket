@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import com.ditchoom.file.native.ditchoom_mac_battery
import com.ditchoom.io.ExperimentalIoApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.withContext

@ExperimentalIoApi
actual val PowerSource.Companion.System: PowerSource get() = MacPower

private object MacPower : PowerSource {
    /** The system is asked across processes, so not on the caller's thread. */
    override suspend fun read(): Power = withContext(blockingThreads) { powerOf(ditchoom_mac_battery()) }
}
