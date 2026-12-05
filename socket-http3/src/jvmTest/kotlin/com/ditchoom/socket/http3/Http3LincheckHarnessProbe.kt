package com.ditchoom.socket.http3

import org.jetbrains.lincheck.LincheckAssertionError
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * Proves Lincheck's instrumentation is live in this module: a counter incremented non-atomically must be caught. If
 * this fails, every other Lincheck result in `:socket-http3` is void (Lincheck fails open; see the root module's probe).
 */
class Http3LincheckHarnessProbe {
    private var counter = 0

    @Operation
    fun increment(): Int = ++counter

    @Operation
    fun get(): Int = counter

    @Test
    fun lincheckDetectsAGuaranteedRace() {
        assertFailsWith<LincheckAssertionError> {
            ModelCheckingOptions()
                .threads(2)
                .actorsPerThread(2)
                .check(this::class)
        }
    }
}
