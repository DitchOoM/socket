@file:OptIn(ExperimentalMultiplatform::class)

package com.ditchoom.sansio.testkit

/**
 * JUnit 5's test annotation where there is one (the JVM and Android), carried beside kotlin-test's `@Test` (JUnit 4
 * there) so [ContractSuite] runs under either framework; dropped on every other target.
 */
@OptionalExpectation
internal expect annotation class JupiterTest()
