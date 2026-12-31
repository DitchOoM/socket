package com.ditchoom.quic

import kotlin.test.Test
import kotlin.test.assertIs

/**
 * The proofs that a server without [EarlyData.Accepted] has no call that hands over 0-RTT data, that an accept says how long it waits, and that an
 * abort says why. Each refusal has a control that compiles, so a refusal is the type's and not a typo's.
 */
class QuicMisuseDoesNotCompileTest {
    private val prelude =
        "package probe\nimport com.ditchoom.address.*\nimport com.ditchoom.io.*\nimport com.ditchoom.outcome.*\n" +
            "import com.ditchoom.quic.*\nimport com.ditchoom.transport.*\nimport com.ditchoom.transport.tls.*\n" +
            "import kotlin.time.Duration.Companion.seconds\n"

    private fun compiles(body: String) {
        val r = CompileProbe.compile(prelude + body)
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }

    private fun refused(body: String) {
        assertIs<CompileProbe.Result.Refused>(CompileProbe.compile(prelude + body))
    }

    private fun bind(
        early: String,
        handler: String,
    ) = "suspend fun f(e: QuicEngine, id: TlsIdentity): Outcome<Unit, NotBound> =\n" +
        "    bindQuic(e, BindTo.anyAddress(Port(1)), Alpn(\"a\"), QuicTlsConfig.of(id)$early) { serve { $handler } }\n"

    @Test
    fun theControlsCompile() {
        compiles(bind("", "acceptEach { it.send.closeWrite().fold({ }, { }) }.let { }"))
        compiles(bind(", EarlyData.Accepted", "acceptEachEarly { val arrival: Arrival<QuicStream> = it; println(arrival) }.let { }"))
        compiles(bind(", EarlyData.Accepted", "acceptEach { it.send.closeWrite().fold({ }, { }) }.let { }"))
        compiles("fun f(x: QuicListener<EarlyQuicConnection>): QuicListener<QuicConnection> = x\n")
        compiles("suspend fun f(x: QuicListener<QuicConnection>) = x.accept(Deadline.Within(1.seconds))\n")
        compiles("suspend fun f(x: QuicConnection) = x.abort(QuicAppErrorCode(1))\n")
        compiles("suspend fun f(x: QuicConnection): ShutdownReport = x.close()\n")
        compiles("suspend fun f(x: QuicConnection): Outcome<QuicStream, StreamNotOpened> = x.open()\n")
        compiles(
            "fun f(x: StreamNotOpened): Int = when (x) { is StreamNotOpened.ConnectionEnded -> 1; StreamNotOpened.DeadlinePassed -> 2; " +
                "is StreamNotOpened.Intercepted -> 3 }\n",
        )
    }

    @Test
    fun aServerThatDidNotAcceptEarlyDataHasNoCallThatHandsItOver() {
        refused(bind("", "acceptEachEarly { val arrival: Arrival<QuicStream> = it; println(arrival) }.let { }"))
        refused("suspend fun f(x: QuicConnection) = x.acceptUniEachEarly { }\n")
        refused("fun f(x: QuicListener<QuicConnection>): QuicListener<EarlyQuicConnection> = x\n")
    }

    /** What a plain accept hands over is the stream: there is no early case of it to forget. */
    @Test
    fun aPlainAcceptHandsOverNoArrival() =
        refused(bind("", "acceptEach { val arrival: Arrival<QuicStream> = it; println(arrival) }.let { }"))

    @Test
    fun noOptionTurnsEarlyDataOn() {
        refused("fun f(x: QuicServerOptions) = x.withEarlyData(EarlyData.Accepted)\n")
        refused("fun f(x: QuicServerOptions) = x.withEarlyDataRule(EarlyDataRule.Accepted)\n")
    }

    @Test
    fun anAcceptWithoutAnAnswerToHowLongIsRefused() = refused("suspend fun f(x: QuicListener<QuicConnection>) = x.accept()\n")

    @Test
    fun anAbortSaysWhyWithACodeOfTheApps() {
        refused("suspend fun f(x: QuicConnection) = x.abort()\n")
        refused("suspend fun f(x: QuicConnection) = x.abort(QuicError.NoError)\n")
        refused("suspend fun f(x: QuicConnection) = x.close(QuicError.NoError)\n")
    }

    @Test
    fun aWhenOverWhatAnAcceptAnswersNeedsTheDeadline() {
        compiles(
            "fun f(x: QuicAccept<QuicConnection>): Int = when (x) { is QuicAccept.Accepted -> 1; QuicAccept.DeadlinePassed -> 2; " +
                "QuicAccept.StoppedAccepting -> 3 }\n",
        )
        refused("fun f(x: QuicAccept<QuicConnection>): Int = when (x) { is QuicAccept.Accepted -> 1; QuicAccept.StoppedAccepting -> 3 }\n")
    }
}
