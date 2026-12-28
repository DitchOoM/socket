package com.ditchoom.ownership

import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.config.Services
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals

private val MARK = Regex("<!([A-Z_]+)!>")
private val REPORT = Regex("^\\[([A-Z_]+)]")

private const val RULES = """
owned test/Link close
owned test/Once drop
owned test/Now end
makes test/Links.link
carries test/Answer
collected test/collected
takes test/take
takes test/Link.run
guard test/held
cancellable kotlinx/coroutines/withContext
cancellable kotlinx/coroutines/Deferred.await
unwraps com/ditchoom/outcome/Outcome.fold
unwraps com/ditchoom/outcome/orReturn
unwraps com/ditchoom/outcome/getOrElse
timer kotlinx/coroutines/delay
launch test/Allowed.start
arrival kotlinx/coroutines/channels/ReceiveChannel.receive
arrival kotlinx/coroutines/channels/ReceiveChannel.tryReceive
arrival kotlinx/coroutines/channels/ReceiveChannel.iterator
arrival kotlinx/coroutines/flow/emitAll
arrival test/Arrived.take
"""

/** What the tests' sources share: owned types, and calls that make, lend and take them. */
private const val WORLD = """
package test
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.*
open class Link { suspend fun close() {}; suspend fun send(x: Int) {}; suspend fun run() {}; val number = 1 }
class Once { suspend fun drop() {} }
class Now { fun end() {} }
class Answer(val link: Link)
class Arrived<E> { suspend fun take(): E = TODO() }
class Keeper(val link: Link)
suspend fun dial(): Link = Link()
suspend fun tryDial(): Outcome<Link> = Outcome(Link())
suspend fun work() {}
suspend fun greet(link: Link) {}
fun note() {}
interface Links { fun link(): Link }
fun collected(): Links = TODO()
"""

private const val OUTCOME = """
package com.ditchoom.outcome
import kotlin.contracts.*
class Outcome<out R>(val held: Any?) {
    @OptIn(ExperimentalContracts::class)
    inline fun <T> fold(ok: (R) -> T, no: (Int) -> T): T {
        contract { callsInPlace(ok, InvocationKind.AT_MOST_ONCE); callsInPlace(no, InvocationKind.AT_MOST_ONCE) }
        return if (held is Int) no(held) else ok(held as R)
    }
}
"""

private const val UNCLAIMED = """
package com.ditchoom.io
class Unclaimed<E : Any> {
    fun offer(element: E) {}
    inline fun <R> poll(got: (E) -> R, none: () -> R): R = none()
    suspend inline fun <R> next(got: (E) -> R, over: () -> R): R = over()
    suspend fun take(): E = TODO()
}
"""

/**
 * Compiles [marked] with the checkers and compares what they report with its marks: `<!NAME!>` stands on the line of a report, as in the
 * Kotlin repository's own checker tests. A source without marks has to compile.
 */
internal fun check(marked: String) {
    val dir = createTempDirectory("ownership").toFile()
    try {
        val rules = dir.resolve("ownership.txt").apply { writeText(RULES) }
        val source = "package test\nimport kotlinx.coroutines.*\n" + marked
        dir.resolve("World.kt").writeText(WORLD)
        dir.resolve("Outcome.kt").writeText(OUTCOME)
        dir.resolve("Unclaimed.kt").writeText(UNCLAIMED)
        dir.resolve("Test.kt").writeText(source.replace(MARK, ""))
        val expected = source.lines().flatMapIndexed { at, line -> MARK.findAll(line).map { "${at + 1} ${it.groupValues[1]}" } }
        val found = ArrayList<String>()
        val said = ArrayList<String>()
        val other = ArrayList<String>()
        val messages =
            object : MessageCollector {
                override fun clear() = Unit

                override fun hasErrors() = false

                override fun report(
                    severity: CompilerMessageSeverity,
                    message: String,
                    location: CompilerMessageSourceLocation?,
                ) {
                    val name = REPORT.find(message)?.groupValues?.get(1)
                    if (name != null) said += "${location?.line} $message"
                    if (name != null) {
                        found += "${location?.line} $name"
                    } else if (severity.isError) {
                        other += "$message at $location"
                    }
                }
            }
        val path = System.getProperty("java.class.path").split(File.pathSeparator)
        val arguments =
            K2JVMCompilerArguments().apply {
                freeArgs = listOf(dir.path)
                destination = dir.resolve("out").path
                noStdlib = true
                noReflect = true
                classpath = path.filter { "kotlin-stdlib" in it || "kotlinx-coroutines" in it }.joinToString(File.pathSeparator)
                pluginClasspaths = arrayOf(System.getProperty("ownership.jar"))
                warningLevels = arrayOf("LAUNCH_WITHOUT_END:error", "LOST_ON_CANCEL:error", "SHIELD_RAISES:error", "NOT_GIVEN_BACK:error", "UNDELIVERED_ELEMENT:error", "ATOMIC_START:error", "FLOW_OF_TAKEN:error", "UNDRAINED:error", "TOLD_TOO_EARLY:error")
                pluginOptions = arrayOf("plugin:$PLUGIN_ID:rules=${rules.path}")
            }
        val exit = K2JVMCompiler().exec(messages, Services.EMPTY, arguments)
        assertEquals(emptyList(), other)
        assertEquals(expected, found.sortedBy { it.substringBefore(' ').toInt() }, said.joinToString("\n"))
        assertEquals(if (expected.isEmpty()) ExitCode.OK else ExitCode.COMPILATION_ERROR, exit)
    } finally {
        dir.deleteRecursively()
    }
}
