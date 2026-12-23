package com.ditchoom.io

import kotlin.test.Test
import kotlin.test.assertIs

/**
 * The proofs that what [Droppable] promises is the compiler's: every one is a [TakeOnce], so a release is once and a cancellation does not
 * stop it. Another class cannot be a [Droppable] (it is sealed), and a subclass of [TakeOnce] cannot replace its `drop`. Each refusal has a
 * control that compiles, so a refusal is the type's and not a typo's.
 */
class DroppableDoesNotCompileTest {
    private val prelude =
        "@file:OptIn(com.ditchoom.io.InternalIoApi::class)\n" +
            "package probe\nimport com.ditchoom.io.*\n"

    private fun compiles(body: String) {
        val r = CompileProbe.compile(prelude + body)
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }

    private fun refused(body: String) {
        assertIs<CompileProbe.Result.Refused>(CompileProbe.compile(prelude + body))
    }

    @Test
    fun theControlsCompile() {
        compiles("class Mine : TakeOnce<String>(\"x\") { override suspend fun onAbandoned(value: String) = Unit }\n")
        compiles("fun f(d: Droppable) = d\nfun g() = f(HoldsNothing)\n")
    }

    @Test
    fun aClassOfOwnCannotBeDroppable() {
        refused("class Mine : Droppable { override suspend fun drop() = Unit }\n")
    }

    @Test
    fun anObjectOfOwnCannotBeDroppable() {
        refused("val mine = object : Droppable { override suspend fun drop() = Unit }\n")
    }

    @Test
    fun aTakeOnceCannotReplaceItsDrop() {
        refused(
            "class Mine : TakeOnce<String>(\"x\") {\n" +
                "    override suspend fun onAbandoned(value: String) = Unit\n" +
                "    override suspend fun drop() = Unit\n" +
                "}\n",
        )
    }
}
