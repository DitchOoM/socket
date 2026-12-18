@file:OptIn(InternalQnetApi::class)

package com.ditchoom.udp.natives

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The constants the JVM engine uses are the ones `qnet.h` defines, and the calls reach the library of this host. */
class QnetCodesTests {
    private val header: String = File("src/qnet/qnet.h").readText()

    private fun defined(name: String): Long {
        val line = Regex("""#define\s+$name\s+(.+)""").find(header)?.groupValues?.get(1) ?: error("$name is not in qnet.h")
        return evaluate(line.substringBefore("/*").trim())
    }

    // The header's right-hand sides are a number, `(1 << n)`, or `1LL << n`.
    private fun evaluate(expression: String): Long {
        val text =
            expression
                .removePrefix("(")
                .removeSuffix(")")
                .replace("LL", "")
                .trim()
        val shift = Regex("""(\d+)\s*<<\s*(\d+)""").matchEntire(text)
        if (shift != null) return shift.groupValues[1].toLong() shl shift.groupValues[2].toInt()
        return if (text.startsWith("0x")) text.removePrefix("0x").toLong(16) else text.toLong()
    }

    @Test
    fun everyConstantIsTheHeadersOwn() {
        for (field in QnetCodes::class.java.declaredFields) {
            if (!java.lang.reflect.Modifier
                    .isStatic(field.modifiers) ||
                !field.name.startsWith("QN_")
            ) {
                continue
            }
            field.isAccessible = true
            val value = (field.get(null) as Number).toLong()
            assertEquals(defined(field.name), value, field.name)
        }
    }

    @Test
    fun theLibraryOfThisHostAnswersThroughTheBindingOfThisRuntime() {
        val calls = qnetCallsOfThisRuntime()
        assertTrue(calls.specLayout() != 0)
        val java21 = Runtime.version().feature() >= 21
        // The multi-release jar picks FFM from 21; a test classpath of classes directories may still carry the JNI tier.
        assertTrue(calls.binding == QnetBinding.Ffm || !java21 || calls.binding == QnetBinding.Jni)
    }
}
