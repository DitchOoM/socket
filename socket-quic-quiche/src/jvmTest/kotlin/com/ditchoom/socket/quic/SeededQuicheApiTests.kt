package com.ditchoom.socket.quic

import kotlin.test.Test
import kotlin.test.assertEquals

/** [SeededQuicheApi] pins quiche's draws around exactly the calls [CallerClockQuicheApi] pins its clock around. */
class SeededQuicheApiTests {
    @Test
    fun theSeededCallsAreTheClockedCalls() {
        fun declared(type: Class<*>): List<String> =
            type.declaredMethods
                .filter {
                    !it.isSynthetic &&
                        java.lang.reflect.Modifier
                            .isPublic(it.modifiers)
                }.map { it.name.substringBefore('-') + it.parameterTypes.joinToString(",", "(", ")") { p -> p.simpleName } }
                .sorted()
        assertEquals(declared(CallerClockQuicheApi::class.java), declared(SeededQuicheApi::class.java))
    }
}
