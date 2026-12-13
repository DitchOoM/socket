package com.ditchoom.sansio.testkit.conformance

/** The target the tests run on, as a replay line names it. */
internal expect fun platformName(): String

/**
 * How many times the JVM budget a target is given: the tables' budgets are set on the JVM, and a Kotlin/Native or JS test
 * binary is slower for reasons that say nothing about the table (2 s JVM, 6 s native, 10 s JS).
 */
internal expect fun budgetScale(): Int
