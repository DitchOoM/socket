package com.ditchoom.api.ksp

import com.google.devtools.ksp.processing.KSPLogger
import com.google.devtools.ksp.symbol.KSNode

/**
 * Where a processor says what is wrong: always at the declaration it is about, so the build output names the source line. Counts
 * its errors; a front end that has one for an interface generates nothing for that interface.
 */
public class Diagnostics(
    private val logger: KSPLogger,
    private val tool: String,
) {
    /** How many errors were reported since the last [reset]. */
    public var errors: Int = 0
        private set

    /** Whether anything was reported since the last [reset]. */
    public val hasErrors: Boolean get() = errors > 0

    /** Forgets the errors of the interface that was just looked at. */
    public fun reset() {
        errors = 0
    }

    /** An error at [at]: the build fails and the line is named. */
    public fun error(
        message: String,
        at: KSNode,
    ) {
        errors++
        logger.error("$tool: $message", at)
    }

    /** A note at [at]: shown in the build output, never a failure. */
    public fun note(
        message: String,
        at: KSNode,
    ) {
        logger.info("$tool: $message", at)
    }
}
