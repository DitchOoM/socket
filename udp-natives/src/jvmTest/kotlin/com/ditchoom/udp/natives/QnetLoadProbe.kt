@file:OptIn(InternalQnetApi::class)

package com.ditchoom.udp.natives

import java.nio.file.Path

/**
 * The child JVM of [QnetLoadCheckTests]: loads the library at the one argument through the JNI binding and prints what the
 * load answered, one line, so the test reads a refusal of a process that has loaded no other copy of the library.
 */
fun main(args: Array<String>) {
    println(
        try {
            val jni = QnetLibrary.jniFrom(Path.of(args.single()))
            "LOADED abi=${jni.abiVersion()}"
        } catch (refusal: QnetLoadRefusal.MissingSymbol) {
            "MISSING ${refusal.missing.joinToString(",")}"
        } catch (refusal: QnetLoadRefusal) {
            "REFUSED ${refusal::class.simpleName}"
        },
    )
}
