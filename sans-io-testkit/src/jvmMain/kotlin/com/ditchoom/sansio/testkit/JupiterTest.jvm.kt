package com.ditchoom.sansio.testkit

// compileOnly: the consumer's own test runtime brings JUnit 5, or not; an absent annotation class is ignored at runtime.
internal actual typealias JupiterTest = org.junit.jupiter.api.Test
