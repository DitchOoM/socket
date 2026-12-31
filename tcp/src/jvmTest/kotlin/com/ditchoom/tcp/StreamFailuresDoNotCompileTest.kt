package com.ditchoom.tcp

import kotlin.test.Test
import kotlin.test.assertIs

/**
 * The proofs that a call's failures are a type: a failure a call cannot have is not in its type, and a `when` over a call's failures
 * has no `else` to hide a case in. Each refusal has a control that compiles, so a refusal is the type's and not a typo's.
 */
class StreamFailuresDoNotCompileTest {
    private val prelude =
        "package probe\nimport com.ditchoom.io.*\nimport com.ditchoom.tcp.*\nimport com.ditchoom.buffer.*\n" +
            "import com.ditchoom.outcome.*\n"

    private fun compiles(body: String) {
        val r = CompileProbe.compile(prelude + body)
        assertIs<CompileProbe.Result.Compiled>(r, (r as? CompileProbe.Result.Refused)?.messages)
    }

    private fun refused(body: String) {
        assertIs<CompileProbe.Result.Refused>(CompileProbe.compile(prelude + body))
    }

    @Test
    fun theControlsCompile() {
        compiles("suspend fun f(c: TcpConnection): Outcome<Int, ReadAtLeastFailed> = c.read { 1 }\n")
        compiles("suspend fun f(c: TcpConnection): Outcome<Unit, Failure> = c.write { }\n")
        compiles("suspend fun f(c: TcpConnection): Outcome<Unit, CloseWriteFailed> = c.closeWrite()\n")
        compiles("fun f(x: TransferFailed): Int = when (x) { is End -> 1; is DeadlinePassed -> 2 }\n")
        compiles("fun f(x: ReadAllFailed): Int = when (x) { is End -> 1; PartAlreadyRead -> 2 }\n")
        compiles("fun f(x: TrySendFailed): Int = when (x) { is End -> 1; is Busy -> 2; is TooLarge -> 3 }\n")
        compiles("fun f(x: TransferFailed): ReadAtLeastFailed = x\n")
        compiles("fun f(x: TransferFailed): CloseWriteFailed = x\n")
        compiles("fun f(x: HalfCloseNotOnTheWire): CloseWriteFailed = x\n")
        compiles("fun f(x: Busy): TrySendFailed = x\n")
        compiles("fun f(x: DeadlinePassed): TransferFailed = x\n")
        compiles("fun f(x: PartAlreadyRead): ReadAllFailed = x\n")
        compiles("fun f(x: NotDecoded): ReadFailed = x\n")
        compiles("fun f(x: TooLarge): WriteFailed = x\n")
        compiles("fun f(x: LengthMismatch): SendFailed = x\n")
        compiles("fun f(x: Busy): WriteFailed = x\n")
        compiles("fun f(x: NotEncoded): WriteFailed = x\n")
    }

    /** The document's NarrowTypeFromTwoCalls: a write answers any failure, so it does not go out as a close's narrower one. */
    @Test
    fun aWritesFailureIsNotNarrowedToACloseFailure() {
        refused(
            "suspend fun f(c: TcpConnection): Outcome<Unit, CloseWriteFailed> {\n" +
                "    c.write { }.orReturn { return Outcome.failed(it) }\n    return c.closeWrite()\n}\n",
        )
        refused("suspend fun f(c: TcpConnection): Outcome<Unit, TransferFailed> = c.closeWrite()\n")
    }

    @Test
    fun aWhenOverACallsFailuresNeedsEveryCase() {
        refused("fun f(x: TransferFailed): Int = when (x) { is End -> 1 }\n")
        refused("fun f(x: ReadAllFailed): Int = when (x) { is End -> 1 }\n")
        refused("fun f(x: TrySendFailed): Int = when (x) { is End -> 1; is Busy -> 2 }\n")
    }

    @Test
    fun aFailureAcallCannotHaveIsNotOfItsType() {
        refused("fun f(x: HalfCloseNotOnTheWire): TransferFailed = x\n")
        refused("fun f(x: CloseWriteFailed): TrySendFailed = x\n")
        refused("fun f(x: DeadlinePassed): ReadAllFailed = x\n")
        refused("fun f(x: PartAlreadyRead): TransferFailed = x\n")
        refused("fun f(x: NotEncoded): SendFailed = x\n")
        refused("fun f(x: LengthMismatch): TrySendFailed = x\n")
        refused("fun f(x: NotDecoded): ReadAtLeastFailed = x\n")
    }
}
