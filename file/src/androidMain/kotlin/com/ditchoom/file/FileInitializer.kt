package com.ditchoom.file

import android.content.Context
import androidx.startup.Initializer

/**
 * Hands this module the application's [Context] when the process starts, by `androidx.startup`: what [PowerSource.System] asks for the battery.
 * It keeps a reference and starts nothing. An app that does not want it removes the entry from its manifest (`tools:node="remove"`), and the power is
 * then [Power.Unknown], on which [DurabilityPolicy.ByPower] waits for the drive.
 */
class FileInitializer : Initializer<Context> {
    override fun create(context: Context): Context {
        AndroidPower.use(context)
        return context.applicationContext
    }

    override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()
}
