// Failure evidence, build side: the one place that wires what a red or hung test task leaves behind. Applied from the root build.
//
//   1. A run never overwrites an earlier run's bundle. Before the first test task of a build writes into `<module>/build/core-flight`,
//      what an earlier build left there moves to `<module>/build/core-flight-runs/<UTC time of its last write>`; at most
//      RUNS_KEPT runs and RUNS_BYTES bytes are kept per module, oldest dropped first. Off on CI (GITHUB_ACTIONS): a CI job starts
//      from a clean checkout, and its lanes upload `**/build/core-flight/` as it is.
//   2. A task with a red test (or one that crashed or was killed) leaves `core-flight/REPRODUCE.<task>.txt`: the commit, the exact
//      command (one `--tests` per failed test), the properties the command line carried, the JDK and OS, any seed or schedule line
//      the failure text printed, and the replay files the run kept. It names no host, user or absolute path.
//   3. A no-progress watchdog on every test task: when no test starts, ends or prints for NO_PROGRESS seconds (default 420,
//      `-PtestNoProgressSeconds=<n>`, 0 turns it off), and again after each further `-PtestNoProgressSpacing` seconds (default 300:
//      7 and 12 minutes, a third time at 17), every test process of this build (JVM worker, Kotlin/Native test binary,
//      Node) has its stacks written to `core-flight/hang/` BEFORE anything kills it. A Node process writes its own diagnostic report
//      (JavaScript stack, open handles) on SIGUSR2: build.gradle.kts starts it with --report-on-signal.
//   4. On CI (or with `-PtestHangEnds=true`) the hung task's OWN test processes are then ended, so that task is red and the others of the
//      same Gradle call still run and report: at the first dump when no test is running (a process that will not exit), at the second
//      when one is (at the third for Lincheck, whose single checks are that long). Before, the job's watchdog ended the whole call: run 51095266458 lost every task behind :http-tunnel:jsNodeTest.
//      Off elsewhere: a test stopped in a debugger is quiet too.
//
// Passing runs pay one directory listing per test task and one idle thread that wakes every 5 s. Nothing here is on a test's path
// and nothing reaches a published artifact: it is Gradle-side only.
import java.io.File
import org.gradle.api.Named
import org.gradle.api.NamedDomainObjectContainer
import org.gradle.api.file.SourceDirectorySet
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.Callable
import org.gradle.process.CommandLineArgumentProvider
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.gradle.api.tasks.testing.AbstractTestTask
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestOutputEvent
import org.gradle.api.tasks.testing.TestOutputListener
import org.gradle.api.tasks.testing.TestResult

val runsKept = 5
val runsBytes = 200L * 1024 * 1024
val reproduceNamesCap = 30
// 7 minutes: the longest a legitimate test goes without starting, ending or printing is under a minute (the slowest classes measured
// are 25 to 35 s of real waiting); the second dump follows 5 minutes later, and gate-snapshot.sh ends a hung gate after it.
val noProgressSeconds = providers.gradleProperty("testNoProgressSeconds").map { it.toLong() }.orElse(420L)
val noProgressSpacing = providers.gradleProperty("testNoProgressSpacing").map { it.toLong() }.orElse(300L)
val onCi = providers.environmentVariable("GITHUB_ACTIONS").isPresent
val hangEnds = providers.gradleProperty("testHangEnds").map { it.toBoolean() }.orElse(onCi)
val rootCheckout: File = rootDir

// ── 1. one folder per run ───────────────────────────────────────────────────────────────────────────────────────────────

val rotatedThisBuild: MutableSet<String> = ConcurrentHashMap.newKeySet()

fun sizeOf(directory: File): Long = directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }

fun rotatePreviousRun(flight: File) {
    if (onCi || !rotatedThisBuild.add(flight.path)) return
    val files = flight.walkTopDown().filter { it.isFile }.toList()
    val runs = File(flight.parentFile, "core-flight-runs")
    if (files.isNotEmpty()) {
        val last = files.maxOf { it.lastModified() }
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(last))
        var target = File(runs, stamp)
        var n = 2
        while (target.exists()) target = File(runs, "$stamp-${n++}")
        runs.mkdirs()
        Files.move(flight.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }
    val kept = runs.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }.toMutableList()
    while (kept.size > runsKept || (kept.size > 1 && kept.sumOf { sizeOf(it) } > runsBytes)) kept.removeAt(0).deleteRecursively()
}

// ── 2. REPRODUCE.<task>.txt ─────────────────────────────────────────────────────────────────────────────────────────────

class RunFacts(
    val failed: MutableList<String> = java.util.Collections.synchronizedList(ArrayList()),
    val running: MutableMap<String, Long> = ConcurrentHashMap(),
    // Why the watchdog ended this task's processes; empty when it did not. The task fails with it: a Node test task whose process is
    // ended after its last test reported is a success to Gradle.
    val hung: MutableList<String> = java.util.Collections.synchronizedList(ArrayList()),
    // Tests Gradle reported as skipped after they had run for a while: when a test process dies under a test, Gradle marks the test in flight
    // skipped, and the failure names no test.
    val diedUnder: MutableList<String> = java.util.Collections.synchronizedList(ArrayList()),
    val lastProgress: AtomicLong = AtomicLong(System.nanoTime()),
)

val factsByTask: MutableMap<String, RunFacts> = ConcurrentHashMap()

fun commandOutput(
    vararg command: String,
    seconds: Long = 20,
): String =
    try {
        val process = ProcessBuilder(*command).directory(rootCheckout).redirectErrorStream(true).start()
        val text = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(seconds, TimeUnit.SECONDS)) process.destroyForcibly()
        text.trim()
    } catch (e: Exception) {
        ""
    }

// The daemon's own settings the wrapper adds to every command line: not what a run was started with.
val noiseProperties = listOf("user.", "file.", "org.gradle.", "java.", "os.", "sun.", "kotlin.daemon", "idea.")
// Read once, on the Gradle thread, when the first test task starts: the watchdog's thread asks again later and must not run git.
val checkoutCommit: String by lazy { commandOutput("git", "rev-parse", "HEAD") }
val checkoutChanges: Int by lazy { commandOutput("git", "status", "--porcelain").lines().count { it.isNotBlank() } }
val secretish = Regex("(?i)(key|secret|token|passw|credential|signing|auth)")

/**
 * What a QUIC tape (.qtape) does not hold, one line per tape of it that was cut at its cap; empty for a whole tape and for any other
 * recording. Read from the header lines the file starts with (TapeData in :quic-quiche's tests writes them).
 */
fun tapeLosses(file: File): List<String> {
    if (!file.name.endsWith(".qtape")) return emptyList()
    val header = file.useLines(Charsets.ISO_8859_1) { lines -> lines.drop(1).takeWhile { it.isNotEmpty() }.toList() }.associate { it.substringBefore('=') to it.substringAfter('=') }
    val calls = header["calls"].orEmpty().split(',')
    val lost = header["lost"].orEmpty().split(',')
    return header["cut"].orEmpty().split(',').mapIndexedNotNull { i, cut ->
        if (cut != "true") null else "tape ${i + 1} was cut at ${header["capBytes"]} bytes: it holds the first ${calls.getOrNull(i)} calls and not the ${lost.getOrNull(i)} after them, so the replay follows it to the cut and the failure itself is not on it"
    }
}

fun reproduceText(
    task: AbstractTestTask,
    facts: RunFacts,
    flight: File,
): String {
    val commit = checkoutCommit.ifEmpty { "(not a git checkout)" }
    val changed = checkoutChanges
    val start = task.project.gradle.startParameter
    val properties =
        start.projectProperties.filter { (k, _) -> !secretish.containsMatchIn(k) }.map { (k, v) -> "-P$k=$v" } +
            start.systemPropertiesArgs
                .filter { (k, _) -> !secretish.containsMatchIn(k) && noiseProperties.none { k.startsWith(it) } }
                .map { (k, v) -> "-D$k=$v" }
    val failed = facts.failed.toList()
    val ran = (facts.running.keys + (if (task.state.failure != null) facts.diedUnder else emptyList())).toList()
    // One --tests per failed test; a test that began and never ended (a crash, a kill, a hang) is named the same way.
    val names = (failed + ran).distinct()
    val filters =
        if (names.size > reproduceNamesCap) {
            names.map { it.substringBeforeLast('.') }.distinct().take(reproduceNamesCap)
        } else {
            names
        }.joinToString(" ") { "--tests \"$it\"" }
    val launcher =
        (task as? org.gradle.api.tasks.testing.Test)?.let {
            runCatching { it.javaLauncher.get().metadata.javaRuntimeVersion }.getOrNull()
        }
    // Only the files of this task's failed tests: `<Class>/<method>.*` (the directory is shared by every task of the module).
    val failedFiles = failed.map { it.substringBeforeLast('.').substringAfterLast('.') + "/" + it.substringAfterLast('.') + "." }
    val seedLines =
        flight
            .walkTopDown()
            .filter { f -> f.isFile && f.name.endsWith(".failure.txt") && failedFiles.any { f.relativeTo(flight).path.replace('\\', '/').startsWith(it) } }
            .flatMap { f ->
                f.useLines { lines -> lines.filter { !it.trimStart().startsWith("at ") && Regex("(?i)\\b(seed|schedule|interleaving)\\b").containsMatchIn(it) }.take(3).map { l -> "${f.name}: ${l.trim().take(200)}" }.toList() }
            }.take(10)
            .toList()
    val replays = flight.walkTopDown().filter { f -> f.isFile && (f.name.contains(".replay.") || Regex("""\.client-\d+\.trace$|\.tape-\d+\.qtape$""").containsMatchIn(f.name)) && failedFiles.any { f.relativeTo(flight).path.replace('\\', '/').startsWith(it) } }.map { it.relativeTo(rootCheckout).path.replace('\\', '/') }.toList()
    return buildString {
        appendLine("REPRODUCE: ${task.path}")
        appendLine("commit: $commit" + if (changed > 0) " (plus $changed uncommitted changes in the checkout this ran from: commit them to be sure of the same code)" else "")
        appendLine("command: ./gradlew ${task.path} $filters ${properties.joinToString(" ")}".trimEnd())
        appendLine("jdk: ${launcher ?: ("the Gradle JVM " + System.getProperty("java.runtime.version") + "; the test binary has none")}  os: ${System.getProperty("os.name")} ${System.getProperty("os.arch")}  gradle: ${task.project.gradle.gradleVersion}")
        appendLine("failed tests: ${if (failed.isEmpty()) "none reported (the task ended without a result: a crash, a kill or a build failure)" else failed.joinToString(", ")}")
        if (ran.isNotEmpty()) appendLine("began and never ended (or was in flight when the test process died): ${ran.joinToString(", ")}")
        if (seedLines.isNotEmpty()) {
            appendLine("seed or schedule lines the failures printed:")
            seedLines.forEach { appendLine("  $it") }
        } else {
            appendLine("seed or schedule: none printed; this run is not seeded from the command line")
        }
        if (replays.isNotEmpty()) {
            appendLine("replay: the recording of this failure is kept. Play it on virtual time, on any machine (prints same, or where it first differed):")
            replays.forEach { path ->
                appendLine("  ./gradlew replayRecording -Pfile=$path")
                tapeLosses(File(rootCheckout, path)).forEach { appendLine("    $it") }
            }
            appendLine("  (a QUIC trace pair replays the order of datagrams and timers through quiche, not thread races; a QUIC tape (.qtape) reruns the failed test with the core answered from what quiche answered when it failed: same, DIFFERENT at call N, followed, no failure (the code was mended without another call, or the cause is outside the tape), or followed to the cut; a FakeNetwork recording replays the real TCP client path against the recorded peer; a sans-io recording replays the protocol machine: HTTP/1, HTTP/2)")
        } else {
            appendLine("replay: none kept. A test on virtual time or a testkit FakeNetwork has no real clock in it: the command above IS its replay. A test that needed real time or a real network has none")
        }
        appendLine("earlier runs of this module: build/core-flight-runs/")
    }
}

// ── 3. the no-progress watchdog ─────────────────────────────────────────────────────────────────────────────────────────

val javaCommandLines = java.util.concurrent.ConcurrentHashMap<Long, String>()

/**
 * The command line of [process]. Windows tells Java none of any process, so a JVM is asked for its own there: without it the watchdog found
 * no test process on Windows and wrote no stacks. One that did not answer is asked again the next time.
 */
fun commandLineOf(process: ProcessHandle): String {
    val info = process.info()
    val told = info.commandLine().orElse("")
    if (told.isNotEmpty()) return told
    val command = info.command().orElse("")
    if (File(command).name.lowercase() !in setOf("java", "java.exe")) return command
    javaCommandLines[process.pid()]?.let { return it }
    val jcmd = File(command).parentFile.resolve(if (command.endsWith(".exe", ignoreCase = true)) "jcmd.exe" else "jcmd")
    if (!jcmd.exists()) return command
    val answer = commandOutput(jcmd.path, "${process.pid()}", "VM.command_line", seconds = 60)
    if (!answer.contains("java_command:")) return command
    return answer.also { javaCommandLines[process.pid()] = it }
}

fun isTestProcess(process: ProcessHandle): Boolean {
    val line = commandLineOf(process)
    return line.contains("Gradle Test Executor") || line.contains(".kexe") || line.contains("/node ") || line.endsWith("/node")
}

fun isNode(info: ProcessHandle.Info): Boolean = File(info.command().orElse("")).name == "node"

/**
 * Whether [process] runs [task]'s tests: a JVM worker's command line names the task's working directory (`<module>/build/tmp/<task>/work`),
 * a Kotlin/Native one the test binary and a Node one the compiled test module, both inside the module's or the root's build directory.
 */
fun runsTestsOf(
    task: AbstractTestTask,
    process: ProcessHandle,
): Boolean {
    val info = process.info()
    val line = commandLineOf(process).replace('\\', '/')
    val module = task.project.layout.buildDirectory.get().asFile.path.replace('\\', '/')
    return when {
        line.contains("Gradle Test Executor") -> line.contains("$module/tmp/${task.name}/work")
        line.contains(".kexe") -> line.contains("$module/bin/")
        isNode(info) -> task.name.contains("Node") && nodeModuleOf(task).let { line.contains("/$it/") }
        else -> false
    }
}

/** The npm package Kotlin compiles this project's JS or Wasm tests into: `build/<js|wasm>/packages/<root>-<module>-test` (with `-wasm-js` for Wasm). */
fun nodeModuleOf(task: AbstractTestTask): String {
    val path = if (task.project == rootProject) "" else task.project.path.replace(':', '-')
    return rootProject.name + path + (if (task.name.startsWith("wasm")) "-wasm-js" else "") + "-test"
}

fun writeStacks(
    task: AbstractTestTask,
    process: ProcessHandle,
    out: File,
    stem: String,
) {
    val pid = process.pid()
    val info = process.info()
    val line = commandLineOf(process)
    if (isNode(info)) {
        // The report lands in --report-directory (this directory), named by Node with the pid in it.
        val note = File(out, "$stem.threads.txt")
        // Only a test process of this task was started with --report-on-signal; SIGUSR2 would end any other Node (npm, another tool).
        if (!runsTestsOf(task, process)) {
            note.writeText("pid $pid: a Node process that does not run ${task.path}'s tests; no report was asked for\n")
            return
        }
        commandOutput("kill", "-USR2", "$pid")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        var report: File? = null
        while (report == null && System.nanoTime() < deadline) {
            Thread.sleep(250)
            report = out.listFiles { f -> f.name.startsWith("report.") && f.name.contains(".$pid.") && f.name.endsWith(".json") }.orEmpty().maxByOrNull { it.lastModified() }
        }
        // build.gradle.kts asks for a report without the environment (tokens of a CI step). One that has it all the same is not kept.
        if (report != null && report.readText().contains("\"environmentVariables\"")) {
            report.delete()
            note.writeText("pid $pid: the report held the process environment and was deleted (was --report-exclude-env lost?)\n")
            return
        }
        note.writeText(if (report == null) "pid $pid: Node wrote no report within 15 s of SIGUSR2\n" else "the diagnostic report of pid $pid (javascriptStack, libuv: the open handles) is ${report.name}\n")
        return
    }
    val os = System.getProperty("os.name").lowercase()
    val command: List<String>? =
        when {
            line.contains("Gradle Test Executor") ->
                info.command().orElse(null)?.let { File(it).parentFile }?.let { bin -> listOf("jcmd", "jcmd.exe").map(bin::resolve).firstOrNull { it.exists() } }?.let { listOf(it.path, "$pid", "Thread.print", "-l") }
            os.contains("mac") -> listOf("sample", "$pid", "3", "-file", File(out, "$stem.sample.txt").path)
            os.contains("linux") && commandOutput("sh", "-c", "command -v gdb") .isNotEmpty() ->
                listOf("gdb", "-p", "$pid", "-batch", "-ex", "thread apply all bt")
            else -> null
        }
    val file = File(out, "$stem.threads.txt")
    if (command == null) {
        file.writeText("pid $pid: no stack tool for this process here\n")
        return
    }
    var output = commandOutput(*command.toTypedArray(), seconds = 60)
    // A runner's kernel lets a process trace only its own children (yama/ptrace_scope 1), and the hung test is not gdb's: there, root asks.
    if (command[0] == "gdb" && onCi && !output.contains("#0 ")) {
        output += "\nasked again as root:\n" + commandOutput("sudo", "-n", *command.toTypedArray(), seconds = 60)
    }
    if (command[0] == "sample") file.writeText("native stacks of pid $pid are in $stem.sample.txt\n$output\n") else file.writeText(output + "\n")
}

/** Ends [task]'s own test processes, never another task's, and never one younger than the silence it is ended for. */
fun endHungProcesses(
    task: AbstractTestTask,
    facts: RunFacts,
    out: File,
    quietSeconds: Long,
) {
    val bornBefore = Instant.now().minusSeconds(quietSeconds)
    val own = ProcessHandle.current().descendants().filter { isTestProcess(it) && runsTestsOf(task, it) }.toList()
    val hung = own.filter { it.info().startInstant().map { born -> !born.isAfter(bornBefore.plusSeconds(30)) }.orElse(false) }
    val said =
        if (hung.isEmpty()) {
            "no test process of ${task.path} is as old as the silence (${own.size} found): nothing was ended"
        } else {
            "HANG: ${task.path} was quiet for $quietSeconds s; ended its own test process(es) ${hung.joinToString(", ") { "${it.pid()}" }} so the other tasks go on. The task is red; its stacks are in ${out.relativeTo(rootCheckout).path}"
        }
    File(out, "${task.name}.hang.txt").appendText(said + "\n")
    task.logger.lifecycle(said)
    if (hung.isNotEmpty() && onCi) task.logger.lifecycle("::error title=Test task hung::$said")
    if (hung.isNotEmpty()) facts.hung += said // before the process goes: the task may end the moment it does
    hung.forEach { it.destroyForcibly() }
}

fun dumpTestProcesses(
    task: AbstractTestTask,
    facts: RunFacts,
    flight: File,
    quietSeconds: Long,
    round: Int,
) {
    val out = File(flight, "hang").also { it.mkdirs() }
    val running = facts.running.keys.toList()
    File(out, "${task.name}.hang.txt").appendText(
        "round $round: no test started, ended or printed for $quietSeconds s in ${task.path}; running now: ${running.ifEmpty { listOf("(no test began)") }.joinToString(", ")}\n",
    )
    // Only this task's own test processes are asked for stacks: the build runs other modules' tests beside it, and their stacks hid the hung one's.
    val all = ProcessHandle.current().descendants().filter { isTestProcess(it) }.toList()
    val own = all.filter { runsTestsOf(task, it) }
    // The launcher script of a native test binary (and the shell it starts) holds no test: its child, the .kexe, does.
    val shells = setOf("bash", "sh", "dash")
    val asked = own.filter { File(it.info().command().orElse("")).name !in shells }
    val header = "HUNG: ${task.path}, test process(es) ${asked.joinToString(", ") { "${it.pid()}" }.ifEmpty { "(none found)" }}, round $round, quiet for $quietSeconds s, " +
        "running tests: ${running.ifEmpty { listOf("(no test began)") }.joinToString(", ")}"
    File(out, "${task.name}.hang.txt").appendText(
        "$header\n" + (all - asked.toSet()).joinToString("") { "  not asked (${if (it in own) "a launcher script of this task" else "another task's test process"}): pid ${it.pid()}\n" },
    )
    asked.forEach { process ->
        val stem = "${task.name}-$round-${process.pid()}"
        writeStacks(task, process, out, stem)
        val stacks = File(out, "$stem.threads.txt")
        if (stacks.exists()) stacks.writeText("$header\nthis file: the stacks of pid ${process.pid()}, asked from its own task's watchdog\n\n" + stacks.readText())
    }
    task.logger.lifecycle(header)
    File(flight, "REPRODUCE.${task.name}.txt").writeText(reproduceText(task, facts, flight))
    task.logger.lifecycle("NO-PROGRESS WATCHDOG: ${task.path} quiet for $quietSeconds s; stacks of its test processes are in ${out.relativeTo(rootCheckout).path}")
}

class ProgressListener(
    private val facts: RunFacts,
) : TestListener,
    TestOutputListener {
    override fun beforeSuite(suite: TestDescriptor) = Unit

    override fun afterSuite(
        suite: TestDescriptor,
        result: TestResult,
    ) = Unit

    override fun beforeTest(testDescriptor: TestDescriptor) {
        facts.lastProgress.set(System.nanoTime())
        facts.running["${testDescriptor.className}.${testDescriptor.name.substringBefore('[').substringBefore('(')}"] = System.nanoTime()
    }

    override fun afterTest(
        testDescriptor: TestDescriptor,
        result: TestResult,
    ) {
        facts.lastProgress.set(System.nanoTime())
        val name = "${testDescriptor.className}.${testDescriptor.name.substringBefore('[').substringBefore('(')}"
        facts.running.remove(name)
        if (result.resultType == TestResult.ResultType.FAILURE) facts.failed += name
        if (result.resultType == TestResult.ResultType.SKIPPED && result.endTime - result.startTime >= 5) facts.diedUnder += name
    }

    override fun onOutput(
        testDescriptor: TestDescriptor,
        outputEvent: TestOutputEvent,
    ) {
        facts.lastProgress.set(System.nanoTime())
    }
}

allprojects {
    tasks.withType<AbstractTestTask>().configureEach {
        val flight = project.layout.buildDirectory.dir("core-flight").get().asFile
        val facts = factsByTask.getOrPut(path) { RunFacts() }
        val listener = ProgressListener(facts)
        addTestListener(listener)
        addTestOutputListener(listener)
        val self = this
        doFirst {
            // A replay plays a file of the run before it: moving that run away first would take the file from under it.
            if (name != "replayKeptRecording") rotatePreviousRun(flight)
            checkoutCommit
            checkoutChanges
            facts.failed.clear()
            facts.diedUnder.clear()
            facts.running.clear()
            facts.hung.clear()
            facts.lastProgress.set(System.nanoTime())
            val limit = noProgressSeconds.get()
            val spacing = noProgressSpacing.get()
            if (limit > 0) {
                Thread {
                    var rounds = 0
                    while (!self.state.executed && rounds < 3) {
                        Thread.sleep(5_000)
                        val quiet = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - facts.lastProgress.get())
                        if (quiet >= limit + spacing * rounds) {
                            dumpTestProcesses(self, facts, flight, quiet, ++rounds)
                            // One model check runs for minutes and says nothing meanwhile (504 s on a 4-core runner, run 51046758225): a Lincheck task
                            // gets a third dump's time, 17 minutes; its CI lanes have a watchdog of their own at 15.
                            val patience = if (self.name.contains("lincheck", ignoreCase = true)) 3 else 2
                            if (hangEnds.get() && (rounds >= patience || facts.running.isEmpty())) endHungProcesses(self, facts, File(flight, "hang"), quiet)
                        }
                    }
                }.also {
                    it.isDaemon = true
                    it.name = "no-progress-watchdog ${self.path}"
                }.start()
            }
        }
        doLast {
            if (facts.hung.isNotEmpty()) throw GradleException(facts.hung.joinToString("\n"))
        }
        // The project's one note task runs after this task whether it passed, failed or crashed (a finalizer always runs).
        finalizedBy("evidenceNote")
    }
}

allprojects {
    // One per project, so that no task is registered while another task set is being configured.
    val flight = layout.buildDirectory.dir("core-flight").get().asFile
    tasks.register("evidenceNote") {
        description = "Writes core-flight/REPRODUCE.<task>.txt for each test task of this project that did not pass"
        val failing = { tasks.withType<AbstractTestTask>().filter { it.state.executed && (it.state.failure != null || factsByTask[it.path]?.failed?.isNotEmpty() == true) } }
        onlyIf { failing().isNotEmpty() }
        doLast {
            flight.mkdirs()
            failing().forEach { File(flight, "REPRODUCE.${it.name}.txt").writeText(reproduceText(it, factsByTask.getValue(it.path), flight)) }
        }
    }
}

// ── 4. `./gradlew replayRecording -Pfile=<recording>` ────────────────────────────────────────────────────────────────────
//
// One command that plays a kept replay recording (`<method>.replay.recording`, named in REPRODUCE.txt) on virtual time, on any machine, and
// prints `same` or the first difference. A recording names the protocols that can play it (its `connection <protocol> at ...` lines); a
// module that plays a protocol has a `KeptReplayTests` class in its jvmTest sources (test-shared/replay-kept's KeptReplay does the work), and
// this gives each such module a `replayKeptRecording` test task that runs only it with `core.replay.file`. The root task runs them all;
// the modules whose protocol is not named skip, and the task fails if none played it, saying which protocols the file names.
// A kind with no player yet (a FakeNetwork's connection recording, a QUIC trace pair, a seat tape) fails with that message.
val replayFile = providers.gradleProperty("file")

/**
 * The recording [given] names, from the repository root or absolute; one of an earlier run of its module is found where that run was moved
 * (`build/core-flight-runs/<time>/`, the latest that holds it), so a path REPRODUCE printed stays good after the next test run.
 */
fun recordingAt(given: String): File? {
    val file = rootDir.resolve(given)
    if (file.isFile) return file
    val parts = file.path.replace('\\', '/').split("/build/core-flight/")
    if (parts.size != 2) return null
    val runs = File(parts[0], "build/core-flight-runs").listFiles { f -> f.isDirectory }.orEmpty().sortedByDescending { it.name }
    return runs.map { File(it, parts[1]) }.firstOrNull { it.isFile }
}
val keptReplaySources = rootProject.layout.projectDirectory.dir("test-shared/replay-kept/kotlin")

fun Project.registerReplayTask() {
    afterEvaluate {
        val jvmTestTask = tasks.findByName("jvmTest") as? org.gradle.api.tasks.testing.Test ?: return@afterEvaluate
        val marker = layout.buildDirectory.file("replay-kept/played.txt").get().asFile
        tasks.register<org.gradle.api.tasks.testing.Test>("replayKeptRecording") {
            description = "Plays the recording given with -Pfile=<path> if this module plays its protocol (see gradle/failure-evidence.gradle.kts)"
            group = "verification"
            testClassesDirs = jvmTestTask.testClassesDirs
            classpath = files(Callable { jvmTestTask.classpath })
            javaLauncher.set(jvmTestTask.javaLauncher)
            // The module's own settings for its JVM tests (native libraries, backend, flags), as jvmTest has them when this task runs.
            jvmArgumentProviders.add(
                CommandLineArgumentProvider {
                    jvmTestTask.jvmArgs.orEmpty() + jvmTestTask.systemProperties.filterKeys { !it.startsWith("core.flight.") }.map { (k, v) -> "-D$k=$v" }
                },
            )
            doFirst { environment(jvmTestTask.environment) }
            useJUnitPlatform()
            filter {
                includeTestsMatching("*KeptReplayTests")
                includeTestsMatching("*KeptSeatTapeReplayTests")
                isFailOnNoMatchingTests = false
            }
            outputs.upToDateWhen { false }
            // What jvmTest needs before it runs (a module's staged natives, generated resources), not its own self-tests.
            dependsOn(
                Callable {
                    jvmTestTask.taskDependencies.getDependencies(jvmTestTask).filter { !it.name.contains("Selftest") && it !is org.gradle.api.tasks.testing.Test }
                },
            )
            testLogging {
                showStandardStreams = true
                events("failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
            doFirst {
                val given = replayFile.orNull ?: throw GradleException("replayRecording needs the recording: ./gradlew replayRecording -Pfile=<path>")
                val path = recordingAt(given)
                    ?: throw GradleException("no recording at $given (a path from the repository root, or absolute)")
                marker.delete()
                systemProperty("core.replay.file", path.absolutePath)
                systemProperty("core.replay.marker", marker.absolutePath)
            }
        }
    }
}

allprojects {
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        val players = file("src/jvmTest").walkTopDown().filter { it.name == "KeptReplayTests.kt" }.toList()
        // The seat tapes (a branch of their own) bring their replay classes into :tcp; their by-file player rides on them where they exist.
        if (path == ":tcp" && file("src/commonJvmTest/kotlin/com/ditchoom/tcp/internal/seat/tape/SeatTapes.kt").isFile) {
            val kotlinExtension = extensions.getByName("kotlin")
            val sourceSets = kotlinExtension.javaClass.getMethod("getSourceSets").invoke(kotlinExtension) as NamedDomainObjectContainer<*>
            sourceSets.matching { (it as Named).name == "jvmTest" }.configureEach {
                val kotlinDirectories = javaClass.getMethod("getKotlin").invoke(this) as SourceDirectorySet
                kotlinDirectories.srcDir(rootProject.file("test-shared/replay-kept-seat/kotlin"))
            }
            registerReplayTask()
            return@withPlugin
        }
        if (players.isEmpty()) return@withPlugin
        // Only a module whose player calls KeptReplay.play (sans-io machine recordings) compiles that helper.
        if (players.any { it.readText().contains("KeptReplay.play") }) {
            // The Kotlin plugin's types are not visible to a script plugin: its source sets are reached through their getters.
            val kotlinExtension = extensions.getByName("kotlin")
            val sourceSets = kotlinExtension.javaClass.getMethod("getSourceSets").invoke(kotlinExtension) as NamedDomainObjectContainer<*>
            sourceSets.matching { (it as Named).name == "jvmTest" }.configureEach {
                val kotlinDirectories = javaClass.getMethod("getKotlin").invoke(this) as SourceDirectorySet
                kotlinDirectories.srcDir(keptReplaySources)
            }
        }
        registerReplayTask()
    }
}

tasks.register("replayRecording") {
    group = "verification"
    description = "Plays a kept replay recording: ./gradlew replayRecording -Pfile=<path>; prints same, or the first difference"
    val startedAt = System.currentTimeMillis()
    // The kind of file says which modules can play it, so only those are compiled: a trace pair is quiche's, a network recording is the testkit's,
    // a seat tape is the tcp module's, any other recording is played by the protocol modules that name it.
    dependsOn(
        Callable {
            val name = replayFile.orNull.orEmpty().substringAfterLast('/')
            val modules =
                when {
                    name.endsWith(".trace") || name.endsWith(".qtape") -> listOf(":quic-quiche")
                    name.endsWith(".network.replay.recording") -> listOf(":testkit")
                    name.endsWith(".rec") -> listOf(":tcp")
                    else -> null
                }
            subprojects
                .filter { modules == null || it.path in modules }
                .flatMap { p -> p.tasks.matching { it.name == "replayKeptRecording" }.toList() }
        },
    )
    doLast {
        val given = replayFile.orNull ?: throw GradleException("replayRecording needs the recording: ./gradlew replayRecording -Pfile=<path>")
        val played = subprojects.filter { it.layout.buildDirectory.file("replay-kept/played.txt").get().asFile.let { f -> f.isFile && f.lastModified() >= startedAt - 2000 } }
        if (played.isEmpty()) {
            val path = recordingAt(given) ?: File(given)
            val names =
                path.inputStream().buffered().use { String(it.readNBytes(64 * 1024), Charsets.ISO_8859_1) }
                    .lineSequence().filter { it.startsWith("connection ") }.map { it.removePrefix("connection ").substringBefore(' ') }.toList()
            val have = subprojects.filter { it.tasks.names.contains("replayKeptRecording") }.map { it.path }
            throw GradleException(
                if (names.isEmpty()) {
                    "$given names no protocol that plays it (an older file, or one with no connection): it cannot be replayed by name"
                } else {
                    "no module plays $names. Modules with a player: $have. Plays: a sans-io recording (.replay.recording, by its connection names), a QUIC trace pair (.client-N.trace), a QUIC tape (.tape-N.qtape), a FakeNetwork recording (.network.replay.recording), a seat tape (.rec, once the seat tapes are merged). Other kinds have no replay command yet"
                },
            )
        }
        println("replayRecording: played by ${played.joinToString { it.path }}: the line REPLAY RESULT above says same, or where it first differed")
    }
}
