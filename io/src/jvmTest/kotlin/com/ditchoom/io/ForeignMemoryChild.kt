@file:OptIn(InternalIoApi::class)

package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread

internal const val APP = "app"
internal const val LOOP = "loop"

/** The process of [ForeignMemoryTests]: an open is prepared, then two threads each make their first buffer. */
object ForeignMemoryChild {
    /** Set by the debugger while it holds the loop, or by the loop once it has its buffer. */
    @JvmField
    @Volatile
    var appMayGo = false

    @JvmStatic
    fun main(args: Array<String>) {
        runBlocking { OpenPreparation { Prepared.Ready }.ensure() }
        println("left to initialise: " + leftToInitialise())
        val loop =
            thread(name = LOOP) {
                // As a pool's first slab: Arena.ofShared().
                BufferFactory.deterministic().allocate(64.bytes).freeIfNeeded()
                appMayGo = true
            }
        val app =
            thread(name = APP) {
                while (!appMayGo) Thread.onSpinWait()
                // As an application's first buffer: MemorySegment.ofBuffer(...).
                BufferFactory.Default.allocate(64.bytes).freeIfNeeded()
            }
        loop.join()
        app.join()
        println("both came back")
    }

    /** Asked of the JVM without initialising them. */
    private fun leftToInitialise(): List<String> {
        val unsafe = Class.forName("jdk.internal.misc.Unsafe")
        val jvm = unsafe.getMethod("getUnsafe").invoke(null)
        val left = unsafe.getMethod("shouldBeInitialized", Class::class.java)
        return listOf(
            "java.lang.foreign.MemorySegment",
            "jdk.internal.foreign.NativeMemorySegmentImpl",
            "jdk.internal.foreign.MemorySessionImpl",
            "jdk.internal.foreign.GlobalSession",
        ).filter { left.invoke(jvm, Class.forName(it, false, null)) as Boolean }
    }
}
