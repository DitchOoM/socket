package com.ditchoom.tcp

import kotlin.test.Test
import kotlin.test.assertIs

/**
 * The proofs that TCP's end verbs are types (O7): a [TcpConnection] is a plain `BidiStream`, so it has no `reset` (a TCP reset kills
 * both directions, that is `abort()`) and no `stop` (TCP cannot ask the peer to stop sending), and it is not a resettable or
 * stoppable half. Each refusal has a control that compiles, so a refusal is the type's and not a typo's.
 */
class TcpHalvesDoNotCompileTest {
    private val prelude =
        "package probe\nimport com.ditchoom.io.*\nimport com.ditchoom.tcp.*\n" +
            "import com.ditchoom.outcome.Failure\nimport com.ditchoom.outcome.Outcome\n"

    private fun compiles(body: String) {
        val r = CompileProbe.compile(prelude + body)
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }

    private fun refused(body: String) {
        assertIs<CompileProbe.Result.Refused>(CompileProbe.compile(prelude + body))
    }

    @Test
    fun theControlsCompile() {
        compiles("suspend fun f(c: TcpConnection): Outcome<Unit, Failure> = c.closeWrite()\n")
        compiles("suspend fun f(c: TcpConnection) = c.close(kotlin.time.Duration.INFINITE)\n")
        compiles("fun f(c: TcpConnection) = c.abort()\n")
        compiles("fun f(c: TcpConnection): BidiStream = c\n")
        compiles("fun f(c: TcpConnection): SendStream = c\n")
        compiles("fun f(c: TcpConnection): ReceiveStream = c\n")
        compiles("suspend fun f(c: TcpConnection) = c.readEach { }\n")
    }

    @Test
    fun resetDoesNotExistOnATcpConnection() {
        refused("fun f(c: TcpConnection) = c.reset(NoCode)\n")
        refused("fun f(c: TcpConnection) = c.reset(0L)\n")
    }

    @Test
    fun stopDoesNotExistOnATcpConnection() {
        refused("fun f(c: TcpConnection) = c.stop(NoCode)\n")
    }

    @Test
    fun aTcpConnectionIsNeitherResettableNorStoppable() {
        refused("fun f(c: TcpConnection): ResettableSendStream<NoCode> = c\n")
        refused("fun f(c: TcpConnection): StoppableReceiveStream<NoCode> = c\n")
    }

    @Test
    fun theOldHalfCloseVerbIsGone() {
        refused("suspend fun f(c: TcpConnection) = c.shutdownWrite()\n")
        refused("suspend fun f(c: TcpConnection) = c.finish()\n")
    }
}
