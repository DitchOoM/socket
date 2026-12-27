@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

/** What an app's code throws on a connection's thread is one operation's failure, unless the machine itself failed. */
class ContainedAppThrowTests {
    @Test
    fun anExceptionIsItselfAndAnErrorIsHeldInOne() {
        val exception = IllegalStateException()
        assertSame(exception, containedAppThrow(exception))
        for (error in listOf(NotImplementedError(), AssertionError(), NoClassDefFoundError("x"), object : Throwable() {})) {
            assertSame(error, assertIs<AppCodeError>(containedAppThrow(error)).asTheAppThrewIt())
        }
    }

    @Test
    fun theMachinesOwnFailureGoesOn() {
        for (machine in listOf(OutOfMemoryError(), StackOverflowError(), InternalError())) {
            assertSame(machine, assertFailsWith<VirtualMachineError> { containedAppThrow(machine) })
        }
    }
}
