package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val system: PowerSource by lazy {
    if (java.lang.System
            .getProperty("os.name")
            .orEmpty()
            .startsWith("Linux")
    ) {
        SysPower(FileSystem.System)
    } else {
        OsPower
    }
}

@ExperimentalIoApi
actual val PowerSource.Companion.System: PowerSource get() = system

private object OsPower : PowerSource {
    override suspend fun read(): Power = withContext(Dispatchers.IO) { powerOf(OsBattery.percent()) }
}
