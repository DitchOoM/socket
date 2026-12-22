package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi

/** An Apple TV has no battery. */
@ExperimentalIoApi
actual val PowerSource.Companion.System: PowerSource get() = PluggedIn

private object PluggedIn : PowerSource {
    override suspend fun read(): Power = Power.NoBattery
}
