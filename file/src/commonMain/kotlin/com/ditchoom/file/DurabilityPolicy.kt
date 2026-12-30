package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi

/**
 * How durable what a program saves must be, given the machine's [Power]. [ByPower] is the default; [Fixed] is one level whatever the power, for
 * a server that would rather be fast than safe, or the other way round; anything else is a function:
 *
 * ```kotlin
 * val policy = DurabilityPolicy { power -> if (power == Power.NoBattery) Durability.OnDisk else Durability.Ordered }
 * ```
 *
 * A [DurabilityFollower] applies a policy to the power as it changes.
 */
@ExperimentalIoApi
fun interface DurabilityPolicy {
    /** The durability to save with on [power]. It is asked again whenever the power is read, so it must be quick. */
    fun durability(power: Power): Durability

    /**
     * On a battery that is not low a save does not wait for the drive: the system has the bytes, and the power that would lose them does not go
     * suddenly. On a low battery, with none, and where nobody can say, it waits until they are on the drive.
     */
    data object ByPower : DurabilityPolicy {
        override fun durability(power: Power): Durability =
            when (power) {
                Power.BatteryNotLow -> onABatteryThatIsNotLow
                Power.BatteryLow, Power.NoBattery, Power.Unknown -> Durability.OnDisk
            }

        override fun toString(): String = "DurabilityPolicy.ByPower"
    }

    /** Always [level]. */
    class Fixed(
        val level: Durability,
    ) : DurabilityPolicy {
        override fun durability(power: Power): Durability = level

        override fun toString(): String = "DurabilityPolicy.Fixed($level)"
    }
}

/** What [DurabilityPolicy.ByPower] asks for on a battery that is not low, for each platform its own line. */
internal expect val onABatteryThatIsNotLow: Durability
