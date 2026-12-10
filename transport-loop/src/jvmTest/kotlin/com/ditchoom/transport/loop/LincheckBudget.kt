package com.ditchoom.transport.loop

/**
 * Multiplier on every Lincheck budget in this module, read from the `LINCHECK_SCALE` environment variable (default 1:
 * the budgets as written). Scales both the scenario count and the invocations per scenario.
 */
internal object LincheckBudget {
    val scale: Int = System.getenv("LINCHECK_SCALE")?.toIntOrNull()?.coerceAtLeast(1) ?: 1

    fun scaled(base: Int): Int = base * scale
}
