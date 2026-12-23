@file:OptIn(InternalQnetApi::class)
@file:Suppress("unused") // Loaded at runtime via multi-release JAR, shadows the commonJvmMain version

package com.ditchoom.udp.natives

/** JDK 21+ shadow of [qnetCallsOfThisRuntime]: the FFM binding. */
@InternalQnetApi
fun qnetCallsOfThisRuntime(): QnetCalls = ffmCalls.ready()

private val ffmCalls = QnetCallsOnce<QnetCalls> { FfmQnetCalls.create() }
