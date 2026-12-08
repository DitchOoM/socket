package com.ditchoom.socket.quic

import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** The JVM and Android half of [SystemEntropyTests]: the class a caller cannot build, subclass or hand a source. */
class SystemEntropyJvmTests {
    @Test
    fun noCallerCanBuildOneOrSubclassIt() {
        val type = SystemEntropy::class.java
        assertTrue(Modifier.isFinal(type.modifiers), "SystemEntropy can be subclassed")
        val callable = type.declaredConstructors.filter { !it.isSynthetic && !Modifier.isPrivate(it.modifiers) }
        assertEquals(emptyList(), callable.map { it.toGenericString() }, "a constructor a caller can reach")
        val taking = type.declaredConstructors.filter { !it.isSynthetic && it.parameterCount > 0 }
        assertEquals(emptyList(), taking.map { it.toGenericString() }, "a constructor that takes a source or a seed")
    }

    @Test
    fun nothingItDeclaresTakesASourceOrASeed() {
        val takers =
            (SystemEntropy::class.java.declaredMethods + SystemEntropy.Companion::class.java.declaredMethods)
                .filter { !it.isSynthetic && it.parameterCount > 0 }
        assertEquals(emptyList(), takers.map { it.toGenericString() }, "a draw or a factory that takes an argument")
    }

    @Test
    fun anUnsharedSourceIsItsOwnAndDrawsDifferently() {
        val a = SystemEntropy.unshared()
        val b = SystemEntropy.unshared()
        assertNotSame(a, b)
        assertNotSame(SystemEntropy.shared, a)
        val drawsA = (0 until 4).map { a.nextLong() }
        val drawsB = (0 until 4).map { b.nextLong() }
        assertNotEquals(drawsA, drawsB, "two sources produced the same first draws")
        assertEquals(8, (drawsA + drawsB).toSet().size, "a draw repeated an earlier one")
    }
}
