@file:OptIn(InternalQnetApi::class)

package com.ditchoom.udp.natives

/**
 * The [QnetCalls] of this runtime: JNI here; on JDK 21+ the multi-release jar shadows this file with the FFM binding.
 *
 * @throws QnetLoadRefusal when the library cannot be made ready; [QnetLoadRefusal.LibraryAbsent] names the `udp-natives-<host>` artifact to add.
 */
@InternalQnetApi
fun qnetCallsOfThisRuntime(): QnetCalls = jniCalls.ready()

private val jniCalls = QnetCallsOnce<QnetCalls> { JniQnetCalls.load() }
