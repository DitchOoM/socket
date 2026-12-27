package com.ditchoom.sansio.testkit

import com.ditchoom.outcome.FailureKind
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.URLClassLoader
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * A later release gives a kind a finer case (`NoConnection.NoSuchHost`), and no app notices. An app is compiled against the outcome of
 * today and run against one of a later release, made here from outcome's own source with a finer case under every one of the eleven. What an app
 * could write that would break then must not compile today.
 */
class FailureKindGrowsTest {
    private val dir: File = Files.createTempDirectory("kinds-grow").toFile()

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    private val today = jarOf(FailureKind::class.java)
    private val stdlib = jarOf(Unit::class.java)

    private fun jarOf(type: Class<*>) =
        File(
            type.protectionDomain.codeSource.location
                .toURI(),
        )

    private fun compile(
        name: String,
        sources: List<String>,
        vararg against: File,
    ): Pair<ExitCode, String> {
        val said = ByteArrayOutputStream()
        val arguments =
            listOf("-d", dir.resolve(name).path, "-no-stdlib", "-no-reflect", "-nowarn", "-jvm-target", "17") +
                listOf(
                    "-classpath",
                    (against.toList() + stdlib).joinToString(File.pathSeparator),
                    "-opt-in=com.ditchoom.outcome.InternalOutcomeApi",
                )
        val code = PrintStream(said, true, "UTF-8").use { K2JVMCompiler().exec(it, *(arguments + sources).toTypedArray()) }
        return code to said.toString("UTF-8")
    }

    private fun compiled(
        name: String,
        sources: List<String>,
        vararg against: File,
    ): File {
        val (code, said) = compile(name, sources, *against)
        assertEquals(ExitCode.OK, code, said)
        return dir.resolve(name)
    }

    private fun source(
        name: String,
        text: String,
    ): String = dir.resolve("$name.kt").apply { writeText(text) }.path

    private val eleven =
        FailureKind::class.java.declaredClasses
            .map { it.simpleName }
            .filter { it != "Companion" }

    /** Outcome as a later release may have it: `Newer` under each of the eleven. */
    private fun later(): File {
        val home = File("../outcome/src/commonMain/kotlin/com/ditchoom/outcome")
        val kinds = home.resolve("FailureKind.kt")
        val grown =
            eleven.fold(kinds.readText()) { text, kind ->
                val carried =
                    when (kind) {
                        "Busy" -> "override val wait: Wait get() = Wait.Unstated"
                        "NeedsUser" -> "override val action: UserAction get() = UserAction.FreeSpace"
                        else -> ""
                    }
                val head = Regex("(?m)^    public sealed interface $kind : FailureKind( \\{)?$")
                assertEquals(1, head.findAll(text).count(), "$kind cannot have a finer case")
                head.replace(text) { found ->
                    val end = if (found.groupValues[1].isEmpty()) " }" else ""
                    "    public sealed interface $kind : FailureKind { public object Newer : $kind { $carried }$end"
                }
            }
        val others = home.listFiles().orEmpty().filter { it.extension == "kt" && it != kinds }
        return compiled("later", others.map { it.path } + source("FailureKind", grown))
    }

    private fun run(
        outcome: File,
        app: File,
        kinds: (ClassLoader) -> List<Any>,
    ): List<Any?> =
        URLClassLoader(
            listOf(outcome, app, stdlib).map { it.toURI().toURL() }.toTypedArray(),
            ClassLoader.getPlatformClassLoader(),
        ).use { loader ->
            val ask = loader.loadClass("AppKt").getMethod("answer", loader.loadClass(FailureKind::class.java.name))
            kinds(loader).map { ask.invoke(null, it) }
        }

    @Test
    fun anAppOfTodayAnswersAFinerKindOfALaterReleaseAsTheKindItIsUnder() {
        assertEquals(11, eleven.size, "$eleven")
        val app = compiled("app", listOf(source("App", APP)), today)
        val plain = { loader: ClassLoader ->
            val values = loader.loadClass("AppKt").getMethod("plain").invoke(null) as List<*>
            values.map { checkNotNull(it) }
        }
        val names = run(today, app, plain).map { "$it".substringBefore(':') }
        assertEquals(eleven.toSet(), names.toSet())

        val finer = { loader: ClassLoader ->
            names.map { loader.loadClass("${FailureKind::class.java.name}\$$it\$Newer").getField("INSTANCE").get(null) }
        }
        val later = later()
        assertEquals(run(today, app, plain), run(later, app, plain))
        assertEquals(run(today, app, plain), run(later, app, finer))
    }

    private fun assertRefused(
        because: String,
        source: String,
        outcome: File = today,
    ) {
        val (code, said) = compile("refused", listOf(source("Refused", "import com.ditchoom.outcome.*\n$source")), outcome)
        assertEquals(ExitCode.COMPILATION_ERROR, code, "compiled, but must not:\n$source")
        assertContains(said, because, message = source)
    }

    /** `kind == FailureKind.NoConnection` would be false for ever if the type had a companion object: the compiler says nothing about it then. */
    @Test
    fun aKindIsNoValue() {
        for (kind in eleven + "Declined.LoginNeeded") {
            assertRefused("companion", "fun ask(kind: FailureKind) = kind == FailureKind.$kind")
        }
    }

    @Test
    fun whoListsOnlyFinerCasesOrValuesMustAddTheKindItself() {
        assertRefused("exhaustive", "fun ask(kind: FailureKind.Declined) = when (kind) { is FailureKind.Declined.LoginNeeded -> 1 }")
        for (kind in eleven - "Busy" - "NeedsUser") {
            val value = kind.replaceFirstChar { it.lowercase() }
            assertRefused("exhaustive", "fun ask(kind: FailureKind.$kind) = when (kind) { FailureKind.$value -> 1 }")
        }
        val later = later()
        for (kind in eleven) {
            assertRefused("exhaustive", "fun ask(kind: FailureKind.$kind) = when (kind) { is FailureKind.$kind.Newer -> 1 }", later)
        }
    }

    private companion object {
        /** The photo app of [FailureKind]'s own documentation, with the name of the kind and the advice before its text. */
        val APP =
            """
            import com.ditchoom.outcome.*

            fun answer(kind: FailureKind): String = when (kind) {
                is FailureKind.Offline -> "Offline: You are offline"
                is FailureKind.NoConnection -> "NoConnection: Cannot reach the server"
                is FailureKind.TooSlow -> "TooSlow: This takes too long"
                is FailureKind.Busy -> "Busy: Busy. Try again soon ${'$'}{kind.wait}"
                is FailureKind.NotSecure -> "NotSecure: This network is not safe, or wants you to sign in"
                is FailureKind.NeedsUser -> "NeedsUser: Change a setting: ${'$'}{kind.action}"
                is FailureKind.Declined.LoginNeeded -> "LoginNeeded: Please log in again"
                is FailureKind.Declined -> "Declined: Not available"
                is FailureKind.PeerBroken -> "PeerBroken: The server has a problem"
                is FailureKind.Stopped -> "Stopped:"
                is FailureKind.WrongCall -> "WrongCall: Something went wrong in the app"
                is FailureKind.Unexpected -> "Unexpected: Something went wrong in the app"
            } + ", " + kind.retry

            fun plain(): List<FailureKind> = listOf(
                FailureKind.offline, FailureKind.noConnection, FailureKind.tooSlow, FailureKind.busy, FailureKind.notSecure,
                FailureKind.needsUser(UserAction.FreeSpace), FailureKind.declined, FailureKind.peerBroken, FailureKind.wrongCall,
                FailureKind.stopped, FailureKind.unexpected,
            )
            """.trimIndent()
    }
}
