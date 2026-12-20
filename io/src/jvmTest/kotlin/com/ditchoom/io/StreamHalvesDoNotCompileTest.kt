package com.ditchoom.io

import kotlin.test.Test
import kotlin.test.assertIs

/**
 * The proofs that the stream halves' capabilities are types (DS4, O7): `reset` is not on a plain [SendStream], `stop` is not
 * on a plain [ReceiveStream], a uni opener's directions are bounds, and an [Arrival.Early] has no read verbs. Each refusal has a
 * control that compiles, so a refusal is the type's and not a typo's.
 */
class StreamHalvesDoNotCompileTest {
    private val prelude = "package probe\nimport com.ditchoom.io.*\n"

    private fun compiles(body: String) {
        val r = CompileProbe.compile(prelude + body)
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }

    private fun refused(body: String) {
        assertIs<CompileProbe.Result.Refused>(CompileProbe.compile(prelude + body))
    }

    @Test
    fun theControlsCompile() {
        compiles("fun f(s: ResettableSendStream<NoCode>) = s.reset(NoCode)\n")
        compiles("fun f(r: StoppableReceiveStream<NoCode>) = r.stop(NoCode)\n")
        compiles("suspend fun f(s: SendStream) = s.closeWrite()\n")
        compiles("suspend fun f(r: ReceiveStream) = r.readEach { }\n")
        compiles("suspend fun f(e: Arrival.Early<BidiStream>) = e.confirmed()\n")
        compiles("fun f(u: UniStreams<SendStream, StoppableReceiveStream<NoCode>>) = u\n")
    }

    @Test
    fun resetDoesNotExistOnAPlainSendStream() {
        refused("fun f(s: SendStream) = s.reset(NoCode)\n")
    }

    @Test
    fun resetDoesNotExistOnAPlainBidiStream() {
        refused("fun f(s: BidiStream) = s.reset(NoCode)\n")
    }

    @Test
    fun stopDoesNotExistOnAPlainReceiveStream() {
        refused("fun f(r: ReceiveStream) = r.stop(NoCode)\n")
    }

    @Test
    fun stopDoesNotExistOnAPlainBidiStream() {
        refused("fun f(s: BidiStream) = s.stop(NoCode)\n")
    }

    @Test
    fun aReceiveStreamHasNoWriteVerbAndASendStreamNoReadVerb() {
        refused("suspend fun f(r: ReceiveStream) = r.closeWrite()\n")
        refused("suspend fun f(s: SendStream) = s.readEach { }\n")
    }

    @Test
    fun aUniOpenerCannotHandOutAReadableOpenedStreamOrAWritableAcceptedOne() {
        refused("fun f(u: UniStreams<ReceiveStream, ReceiveStream>) = u\n")
        refused("fun f(u: UniStreams<SendStream, SendStream>) = u\n")
    }

    @Test
    fun anEarlyArrivalHasNoReadVerbs() {
        refused("suspend fun f(e: Arrival.Early<BidiStream>) = e.readEach { }\n")
        refused("suspend fun f(a: Arrival<BidiStream>) = a.readEach { }\n")
    }

    @Test
    fun aResetCodeOfAnotherCarrierIsRefused() {
        refused(
            "class CodeA : StreamCode { override val end = com.ditchoom.outcome.EndCode.None }\n" +
                "class CodeB : StreamCode { override val end = com.ditchoom.outcome.EndCode.None }\n" +
                "fun f(s: ResettableSendStream<CodeA>) = s.reset(CodeB())\n",
        )
    }
}
