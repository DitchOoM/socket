package com.ditchoom.quic.quiche.natives

import com.ditchoom.testshared.ChildJvm
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * On a JDK before 21 the JNI backend reads a direct buffer's address through `java.nio`, which needs
 * `--add-opens java.base/java.nio=ALL-UNNAMED` on the class path. Without it a connect answers a refusal that names that flag,
 * not an [UnsupportedOperationException] out of `connect`. JDK 21+ binds through FFM and needs no such flag, so it has nothing to refuse.
 */
class NativeAccessTests {
    @Test
    fun aConnectWithoutTheOpensFlagIsRefusedWithTheFlagToAdd() {
        if (Runtime.version().feature() >= 21) return
        val refusal = "NativeAccessClosed(flag=--add-opens java.base/java.nio=ALL-UNNAMED)"
        assertEquals(List(2) { refusal }, answersWithoutTheFlag())
    }

    private fun answersWithoutTheFlag(): List<String> =
        ChildJvm.answers(NativeAccessChild::class.java, NativeAccessChild.ANSWER, options = emptyList())
}
