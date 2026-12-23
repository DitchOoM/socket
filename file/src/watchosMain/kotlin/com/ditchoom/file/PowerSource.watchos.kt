package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi
import platform.WatchKit.WKInterfaceDevice
import kotlin.math.roundToInt

@ExperimentalIoApi
actual val PowerSource.Companion.System: PowerSource get() = WatchPower

/** `WKInterfaceDevice` tells its battery only while it is asked to watch it; whether it is, is the application's, so it is put back. */
private object WatchPower : PowerSource {
    override suspend fun read(): Power =
        onTheMainQueue {
            val device = WKInterfaceDevice.currentDevice()
            val before = device.isBatteryMonitoringEnabled()
            device.setBatteryMonitoringEnabled(true)
            val level = device.batteryLevel
            device.setBatteryMonitoringEnabled(before)
            // -1 where there is none to ask, as in the simulator.
            Power.ofBattery((level * 100).roundToInt())
        }
}
