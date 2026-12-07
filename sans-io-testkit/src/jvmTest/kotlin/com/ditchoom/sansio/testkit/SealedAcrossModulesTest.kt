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
 * Compiles small sources against the built sans-io, as a module outside it would: a class may implement a group
 * (`Failure.Unavailable`), never `Failure`, `End` or a group of `End` directly. The accepted source is the control: it proves the
 * refusals are the sealed rule and not a broken classpath.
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

    private fun assertRefusedAsSealed(source: String) {
        val (code, errors) = compile(source)
        assertEquals(ExitCode.COMPILATION_ERROR, code, "compiled, but must not:\n$source")
        assertTrue("sealed" in errors, "refused for another reason than the sealed rule:\n$errors")
    }

    @Test
    fun aGroupCanBeImplementedOutsideSansIo() {
        val (code, errors) =
            compile(
                """
                import com.ditchoom.sansio.*
                class QueueFull : Failure.Unavailable { override val kind: FailureKind get() = FailureKind.Busy }
                fun next(f: Failure): Int = when (f) { is Failure.Unavailable -> 0; is Failure.Closed -> 1; is Failure.Rejected -> 2 }
                sealed interface Code { object A : Code; class Unrecognized(val raw: Int) : Code }
                fun who(e: End<Code>): Int = when (e) { is End.ByPeer -> 0; is End.ByUs -> 1; is End.Failed -> 2 }
                val policy = ReconnectDecide<Code> { end, _, now -> when (end) { is End.ByPeer.Reset -> when (end.code) { Code.A -> ReconnectDecision.GiveUp; is Code.Unrecognized -> ReconnectDecision.retryAt(now) }; else -> ReconnectDecision.GiveUp } }
                """.trimIndent(),
            )
        assertEquals(ExitCode.OK, code, errors)
    }

    @Test
    fun failureCannotBeImplementedOutsideSansIo() {
        assertRefusedAsSealed(
            """
            import com.ditchoom.sansio.*
            class Fourth : Failure { override val kind: FailureKind get() = FailureKind.Busy }
            """.trimIndent(),
        )
    }

    @Test
    fun noLevelOfEndCanBeImplementedOutsideSansIo() {
        assertRefusedAsSealed("import com.ditchoom.sansio.*\nobject Fourth : End<Nothing>")
        assertRefusedAsSealed(
            "import com.ditchoom.sansio.*\nobject Third : End.ByPeer<Nothing> { override val reason: PeerReason get() = PeerReason.None }",
        )
        assertRefusedAsSealed(
            "import com.ditchoom.sansio.*\nclass Fifth(override val kind: FailureKind, override val detail: EndDetail) : End.Failed.Link",
        )
    }
}
