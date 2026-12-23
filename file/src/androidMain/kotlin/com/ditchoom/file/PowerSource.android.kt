package com.ditchoom.file

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.ditchoom.io.ExperimentalIoApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

@ExperimentalIoApi
actual val PowerSource.Companion.System: PowerSource get() = AndroidPower

/** The last battery broadcast, which the system keeps for whoever asks: nothing is registered, and no permission is needed. */
internal object AndroidPower : PowerSource {
    private sealed interface Application {
        object NotToldYet : Application

        class Told(
            val context: Context,
        ) : Application
    }

    private val application = AtomicReference<Application>(Application.NotToldYet)

    fun use(context: Context) = application.set(Application.Told(context.applicationContext))

    override suspend fun read(): Power =
        when (val app = application.get()) {
            Application.NotToldYet -> Power.Unknown
            // A call into the system's process.
            is Application.Told -> withContext(Dispatchers.IO) { ask(app.context) }
        }

    private fun ask(context: Context): Power {
        val said = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return Power.Unknown
        if (!said.getBooleanExtra(BatteryManager.EXTRA_PRESENT, true)) return Power.NoBattery
        if (said.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false)) return Power.BatteryLow
        val level = said.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = said.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level < 0 || scale <= 0) Power.Unknown else Power.ofBattery(level * 100 / scale)
    }
}
