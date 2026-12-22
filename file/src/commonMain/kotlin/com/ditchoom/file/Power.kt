package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi

/** What keeps this machine running, as far as it bears on losing what the drive does not have yet. */
@ExperimentalIoApi
enum class Power {
    /** It runs on a battery that is not low, plugged in or not: the power does not go away from one moment to the next. */
    BatteryNotLow,

    /** Its battery is low, by the system's own word or at [LOW_PERCENT] percent and less. */
    BatteryLow,

    /** It has no battery: the power can go at any moment. */
    NoBattery,

    /** Nobody here can say. */
    Unknown,

    ;

    internal companion object {
        const val LOW_PERCENT = 20

        /** The power of a machine whose battery holds [percent] of what it can. */
        fun ofBattery(percent: Int): Power =
            when {
                percent !in 0..100 -> Unknown
                percent <= LOW_PERCENT -> BatteryLow
                else -> BatteryNotLow
            }
    }
}

/** Where the [Power] is read. */
@ExperimentalIoApi
fun interface PowerSource {
    /** The power now. It never fails: what cannot be read is [Power.Unknown]. */
    suspend fun read(): Power

    companion object
}

/**
 * This machine's power: Android's battery broadcast, `UIDevice` on iOS, `WKInterfaceDevice` on watchOS, the power sources of a Mac, `/sys` on
 * Linux (native, JVM and Node). A JVM older than 21 on a Mac or on Windows, Node anywhere but on Linux, and a browser answer [Power.Unknown];
 * an Apple TV has no battery. Android needs the application's context, which `androidx.startup` hands this module at the start; an app that
 * removed `FileInitializer` from its manifest gets [Power.Unknown].
 */
@ExperimentalIoApi
expect val PowerSource.Companion.System: PowerSource

/** Asks for nothing: a platform that has no way to tell. */
internal object UnknownPower : PowerSource {
    override suspend fun read(): Power = Power.Unknown
}

/** The [Power] behind the answer of a system call that tells the battery's percentage: [NO_BATTERY] when there is none, else not known. */
internal fun powerOf(answer: Int): Power = if (answer == NO_BATTERY) Power.NoBattery else Power.ofBattery(answer)

private const val NO_BATTERY = -1
