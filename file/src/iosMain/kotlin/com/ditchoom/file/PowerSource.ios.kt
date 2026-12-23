package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi
import platform.UIKit.UIDevice
import kotlin.math.roundToInt

@ExperimentalIoApi
actual val PowerSource.Companion.System: PowerSource get() = DevicePower

/** `UIDevice` tells its battery only while it is asked to watch it; whether it is, is the application's, so it is put back. */
private object DevicePower : PowerSource {
    override suspend fun read(): Power =
        onTheMainQueue {
            val device = UIDevice.currentDevice
            val before = device.batteryMonitoringEnabled
            device.batteryMonitoringEnabled = true
            val level = device.batteryLevel
            device.batteryMonitoringEnabled = before
            // -1 where there is none to ask, as in the simulator.
            Power.ofBattery((level * 100).roundToInt())
        }
}
