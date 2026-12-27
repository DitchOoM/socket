package com.ditchoom.sansio.testkit

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Compiles small sources against the built sans-io, as a module outside it would: a class that opts in as a protocol's author may implement
 * `Failure`, and must say its kind; none may implement `End`, a group of it, or a kind. The accepted source is the control: it proves the
 * refusals are the rule and not a broken classpath.
 */
class SealedAcrossModulesTest {
    private fun compile(source: String): Pair<ExitCode, String> {
        val dir = Files.createTempDirectory("sansio-compile").toFile()
        try {
            val file = File(dir, "Probe.kt").apply { writeText(source) }
            val args =
                arrayOf(
                    file.path,
                    "-d",
                    File(dir, "out").path,
                    "-classpath",
                    System.getProperty("java.class.path"),
                    "-no-stdlib",
                    "-no-reflect",
                    "-jvm-target",
                    "17",
                    "-opt-in=com.ditchoom.sansio.ExperimentalSansIoApi",
                )
            val messages = ByteArrayOutputStream()
            val code = PrintStream(messages, true, "UTF-8").use { K2JVMCompiler().exec(it, *args) }
            return code to messages.toString("UTF-8")
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun assertRefusedAsSealed(source: String) = assertRefused(source, "sealed")

    private fun assertRefused(
        source: String,
        because: String,
    ) {
        val (code, errors) = compile(source)
        assertEquals(ExitCode.COMPILATION_ERROR, code, "compiled, but must not:\n$source")
        assertTrue(because in errors, "refused for another reason than '$because':\n$errors")
    }

    @Test
    fun aProtocolOutsideTheModuleHasItsOwnFailures() {
        val (code, errors) =
            compile(
                """
                import com.ditchoom.outcome.*
                import com.ditchoom.sansio.*
                @OptIn(ProtocolAuthor::class) class QueueFull : Failure { override val kind: FailureKind get() = FailureKind.noConnection }
                fun next(k: FailureKind): Int = when (k) { is FailureKind.Offline, is FailureKind.NoConnection, is FailureKind.TooSlow, is FailureKind.Busy -> 0; is FailureKind.NotSecure, is FailureKind.NeedsUser -> 1; is FailureKind.Declined, is FailureKind.PeerBroken, is FailureKind.WrongCall, is FailureKind.Stopped, is FailureKind.Unexpected -> 2 }
                sealed class Code(override val wire: Long, override val name: String) : WireCode { object A : Code(1, "A"); class Unknown(wire: Long) : Code(wire, "UNKNOWN") }
                fun who(e: End): Int = when (e) { is End.ByPeer -> 0; is End.ByUs -> 1; is End.Broke -> 2 }
                val policy = ReconnectDecide { end, _, now -> when (end) { is End.PeerReset -> when (val c = end.code) { EndCode.None -> ReconnectDecision.GiveUp; is Code -> when (c) { Code.A -> ReconnectDecision.GiveUp; is Code.Unknown -> ReconnectDecision.retryAt(now) }; is WireCode -> ReconnectDecision.GiveUp }; else -> ReconnectDecision.GiveUp } }
                """.trimIndent(),
            )
        assertEquals(ExitCode.OK, code, errors)
    }

    @Test
    fun aFailureWithoutAKindDoesNotCompile() {
        assertRefused("import com.ditchoom.outcome.*\n@OptIn(ProtocolAuthor::class) class Mute : Failure", "val kind: FailureKind")
    }

    @Test
    fun onlyAProtocolsAuthorAddsAFailure() {
        assertRefused(
            "import com.ditchoom.outcome.*\nclass Mine : Failure { override val kind: FailureKind get() = FailureKind.unexpected }",
            "A failure family belongs to a protocol",
        )
    }

    @Test
    fun aKindCannotBeAdded() {
        assertRefusedAsSealed("import com.ditchoom.outcome.*\nobject Twelfth : FailureKind")
        assertRefusedAsSealed("import com.ditchoom.outcome.*\nobject Finer : FailureKind.Declined")
    }

    @Test
    fun noLevelOfEndCanBeImplementedOutsideItsModule() {
        assertRefusedAsSealed("import com.ditchoom.outcome.*\nobject Fourth : End")
        assertRefusedAsSealed("import com.ditchoom.outcome.*\nobject Third : End.ByPeer")
        assertRefusedAsSealed("import com.ditchoom.outcome.*\nobject Fifth : End.Broke")
        assertRefusedAsSealed("import com.ditchoom.outcome.*\nobject Coded : EndCode")
    }

    @Test
    fun sansIosOwnFailuresAreSealed() {
        assertRefusedAsSealed("import com.ditchoom.sansio.*\nobject Mine : SessionFailure")
    }
}
