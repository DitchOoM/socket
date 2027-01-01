@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.io

import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.OneShot
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A wake asked of a clock that may be [drop]ped before the clock has answered it: whichever of the two comes second cancels it. */
@InternalIoApi
open class HeldShot {
    private val shot = AtomicReference<OneShot>(OneShot.None)
    private val dropped = AtomicBoolean(false)

    fun held(by: OneShot) {
        shot.store(by)
        if (dropped.load()) by.cancel()
    }

    fun drop() {
        dropped.store(true)
        shot.load().cancel()
    }
}
