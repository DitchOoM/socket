@file:OptIn(ExperimentalIoApi::class, InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Outcome
import com.sun.management.UnixOperatingSystemMXBean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import java.lang.management.ManagementFactory
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals

/** A lane whose test picks which waiting call runs: the oldest or the newest. */
internal class PickLane : CoroutineDispatcher() {
    private val asked = ArrayDeque<Runnable>()
    val waiting: Int get() = asked.size

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = asked.addLast(block)

    fun runOldest() = asked.removeFirst().run()

    fun runNewest() = asked.removeLast().run()

    suspend fun finish(job: Job) {
        while (!job.isCompleted) {
            while (asked.isNotEmpty()) runOldest()
            yield()
        }
    }
}

/** A second process for [ReplaceBehaviourTests.twoProcessesReplaceOnePath]: says its new file's name, waits for a line, writes. */
object ReplaceChild {
    @JvmStatic
    fun main(args: Array<String>) =
        runBlocking {
            val target = FilePath.of(args[0]).fold({ it }, { error("$it") })
            val answer =
                FileSystem.System.replace(target, Durability.Ordered) {
                    println("CHILD ${this.path.text}")
                    System.`in`.read()
                    write(FilePosition.Start, args[1].toReadBuffer()).fold({ Outcome.Ok }, { Outcome.failed(it) })
                }
            println("DONE ${answer.fold({ "ok" }, { "$it" })}")
        }
}

/** What FileSystem.replace promises on the JVM engine, in forced orders only. */
class ReplaceBehaviourTests {
    private fun fp(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    private fun dir(prefix: String = "review-replace"): Path = Files.createTempDirectory(prefix)

    private fun names(dir: Path): List<String> = Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList().sorted() }

    private fun text(p: Path): String = String(Files.readAllBytes(p))

    private fun mode(p: Path): String = PosixFilePermissions.toString(Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS))

    private fun gid(p: Path): Int = Files.getAttribute(p, "unix:gid", LinkOption.NOFOLLOW_LINKS) as Int

    private fun openDescriptors(): Long =
        (ManagementFactory.getOperatingSystemMXBean() as UnixOperatingSystemMXBean).openFileDescriptorCount

    private fun isMac(): Boolean = System.getProperty("os.name").startsWith("Mac")

    private fun sh(vararg command: String): String {
        val p = ProcessBuilder(*command).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor() == 0) { "${command.toList()}: $out" }
        return out
    }

    // ---- A: the lane is full when the rename is asked for -------------------------------------------------------------

    @Test
    fun aFullLaneAtTheRenameStillReplacesAndLeavesNothingBehind() =
        runTest {
            val lane = PickLane()
            val fs = FileSystem(JvmFileEngine(FileLane(lane, capacity = 2)))
            val d = dir()
            val f = d.resolve("f")
            Files.write(f, "old".toByteArray())
            var answer = "not answered"
            val others = ArrayList<Job>()
            val caller =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    answer =
                        fs
                            .replace(fp("$f"), Durability.None) {
                                // Two other callers of the same file system take the lane's two places while this block runs.
                                repeat(2) {
                                    others +=
                                        this@runTest.launch(start = CoroutineStart.UNDISPATCHED) { fs.metadata(fp("$f")).fold({ }, { }) }
                                }
                                Outcome.Ok
                            }.fold({ "ok" }, { "$it" })
                }
            lane.runOldest() // the open
            while (lane.waiting < 3 && !caller.isCompleted) yield() // two metadata calls, then the close of the new file
            assertEquals(3, lane.waiting)
            lane.runNewest() // the close (FileLane.always takes no place)
            // The rename is asked for with the lane full: it must not be refused. The two other callers still wait in the queue.
            while (!caller.isCompleted) if (lane.waiting > 2) lane.runNewest() else yield()
            others.forEach { lane.finish(it) }
            println("PROBE A answer=$answer names=${names(d)} f=${text(f)}")
            assertEquals(listOf("f"), names(d), "a replace that answered $answer")
            assertEquals("ok", answer)
            assertEquals("", text(f)) // the block wrote nothing: the new file is empty and is what is at the path
        }

    // ---- B: a caller cancelled at every step; what is at the path before every step ----------------------------------

    @Test
    fun aCallerCancelledBeforeTheRenameLeavesTheOldFileAndOneAfterItTheNew() =
        runTest {
            val lane = PickLane()
            val fs = FileSystem(JvmFileEngine(FileLane(lane, capacity = 8)))
            val report = ArrayList<String>()
            for (measured in listOf(false, true)) {
                for (step in 1..7) {
                    val d = dir()
                    val f = d.resolve("f")
                    Files.write(f, "old-old-old".toByteArray())
                    val before = openDescriptors()
                    var answer = "cancelled"
                    val seen = ArrayList<String>()
                    val caller =
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            answer =
                                fs
                                    .replace(fp("$f"), Durability.Ordered) {
                                        write(FilePosition.Start, "new-new-new".toReadBuffer()).fold({ Outcome.Ok }, { Outcome.failed(it) })
                                    }.fold({ "ok" }, { "$it" })
                        }
                    var reached = 0
                    for (i in 1 until step) {
                        while (lane.waiting == 0 && !caller.isCompleted) yield()
                        if (caller.isCompleted) break
                        seen += text(f)
                        lane.runOldest()
                        reached = i
                    }
                    while (lane.waiting == 0 && !caller.isCompleted) yield()
                    seen += text(f)
                    caller.cancel()
                    lane.finish(caller)
                    val line =
                        "step=$step ranBeforeCancel=$reached answer=$answer names=${names(d)} f=${text(f)} " +
                            "fds=${openDescriptors() - before} seenAtPath=${seen.distinct()}"
                    if (measured) report += line
                }
            }
            report.forEach { println("PROBE B $it") }
            // Contract: cancelled before the rename was asked for, the old file stays; once asked for (step 5 on: the rename is queued), it is done.
            for (line in report) {
                check("names=[f] " in line) { line }
                check("fds=0 " in line) { line }
                val step = line.substringAfter("step=").substringBefore(' ').toInt()
                check((if (step <= 4) "f=old-old-old " else "f=new-new-new ") in line) { line }
            }
        }

    // ---- C: things planted at the names a replace would take ----------------------------------------------------------

    @Test
    fun plantedLinksFilesAndDirectoriesAtTheNewFilesNameAreSkipped() =
        runTest {
            val d = dir()
            val f = d.resolve("f")
            Files.write(f, "old".toByteArray())
            val victim = dir("review-victim").resolve("secret")
            Files.write(victim, "secret".toByteArray())
            Files.setPosixFilePermissions(victim, PosixFilePermissions.fromString("rw-------"))
            Files.createSymbolicLink(d.resolve("f.replacing"), victim)
            Files.createSymbolicLink(d.resolve("f.replacing-1"), d.resolve("nowhere"))
            Files.createDirectory(d.resolve("f.replacing-2"))
            Files.write(d.resolve("f.replacing-3"), "another".toByteArray())
            var used = ""
            FileSystem.System
                .replace(fp("$f"), Durability.None) {
                    used = this.path.name
                    write(FilePosition.Start, "new".toReadBuffer()).fold({ Outcome.Ok }, { Outcome.failed(it) })
                }.fold({ }, { error("$it") })
            println("PROBE C used=$used names=${names(d)} f=${text(f)} victim=${text(victim)} ${mode(victim)}")
            assertEquals("f.replacing-4", used)
            assertEquals("new", text(f))
            assertEquals("secret", text(victim))
            assertEquals("rw-------", mode(victim))
            assertEquals(listOf("f", "f.replacing", "f.replacing-1", "f.replacing-2", "f.replacing-3"), names(d))
            assertEquals("another", text(d.resolve("f.replacing-3")))
        }

    // ---- D: two replaces of one path at once, in one process and in two ----------------------------------------------

    @Test
    fun twoReplacesOfOnePathInOneProcess() =
        runTest {
            val lane = PickLane()
            val fs = FileSystem(JvmFileEngine(FileLane(lane, capacity = 8)))
            val d = dir()
            val f = d.resolve("f")
            Files.write(f, "old".toByteArray())
            val gates = listOf(CompletableDeferred<Unit>(), CompletableDeferred<Unit>())
            val used = arrayOf("", "")
            val jobs =
                listOf("AAAA", "BBBB").mapIndexed { i, content ->
                    launch(start = CoroutineStart.UNDISPATCHED) {
                        fs
                            .replace(fp("$f"), Durability.None) {
                                used[i] = this.path.name
                                gates[i].await()
                                write(FilePosition.Start, content.toReadBuffer()).fold({ Outcome.Ok }, { Outcome.failed(it) })
                            }.fold({ }, { error("$it") })
                    }
                }
            // The open of each; the second finds the first name taken and asks for the next.
            while (used.any { it.isEmpty() }) if (lane.waiting > 0) lane.runOldest() else yield()
            val during = names(d)
            gates[1].complete(Unit)
            lane.finish(jobs[1])
            val afterB = text(f)
            gates[0].complete(Unit)
            lane.finish(jobs[0])
            println("PROBE D1 used=${used.toList()} during=$during afterB=$afterB end=${text(f)} names=${names(d)}")
            assertEquals(listOf("f.replacing", "f.replacing-1"), used.toList())
            assertEquals("BBBB", afterB)
            assertEquals("AAAA", text(f))
            assertEquals(listOf("f"), names(d))
        }

    private class Child(
        val process: Process,
        val newFile: String,
        val lines: java.io.BufferedReader,
    )

    private fun child(
        target: Path,
        content: String,
    ): Child {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process =
            ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), ReplaceChild::class.java.name, "$target", content)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
        val lines = process.inputStream.bufferedReader()
        val said = lines.readLine() ?: error("the child ended with ${process.waitFor()}")
        return Child(process, said.removePrefix("CHILD "), lines)
    }

    @Test
    fun twoProcessesReplaceOnePath() {
        val d = dir()
        val f = d.resolve("f")
        Files.write(f, "old".toByteArray())
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r-----"))
        val one = child(f, "ONE-ONE")
        val two = child(f, "TWO")
        val during = names(d)
        val modes = during.associateWith { mode(d.resolve(it)) }
        two.process.outputStream.use { it.write('\n'.code) }
        val twoSaid = two.lines.readLine()
        two.process.waitFor()
        val afterTwo = text(f)
        one.process.outputStream.use { it.write('\n'.code) }
        val oneSaid = one.lines.readLine()
        one.process.waitFor()
        println(
            "PROBE D2 newFiles=${listOf(one.newFile, two.newFile).map { Paths.get(it).fileName }} during=$modes " +
                "two=$twoSaid afterTwo=$afterTwo one=$oneSaid end=${text(f)} ${mode(f)} names=${names(d)}",
        )
        assertEquals(listOf("f", "f.replacing", "f.replacing-1"), during)
        assertEquals("TWO", afterTwo)
        assertEquals("ONE-ONE", text(f))
        assertEquals("rw-r-----", mode(f))
        assertEquals(listOf("f"), names(d))
    }

    /** A process killed in the middle of its replace: the path keeps the old file whole, and the next replace is not in its way. */
    @Test
    fun aProcessKilledInTheMiddle() {
        val d = dir()
        val f = d.resolve("f")
        Files.write(f, "old".toByteArray())
        val one = child(f, "ONE")
        one.process.destroyForcibly().waitFor()
        val afterKill = names(d) to text(f)
        val two = child(f, "TWO")
        two.process.outputStream.use { it.write('\n'.code) }
        two.lines.readLine()
        two.process.waitFor()
        println("PROBE D3 afterKill=$afterKill second=${Paths.get(two.newFile).fileName} end=${text(f)} names=${names(d)}")
        assertEquals(listOf("f", "f.replacing") to "old", afterKill)
        assertEquals("TWO", text(f))
    }

    // ---- E: a scope kept past its block ---------------------------------------------------------------------------------

    @Test
    fun aScopeKeptPastItsBlockAnswersClosed() =
        runTest {
            val d = dir()
            val f = d.resolve("f")
            Files.write(f, "old".toByteArray())
            val fs = FileSystem.System
            var kept: WriteScope? = null
            val before = openDescriptors()
            fs
                .replace(fp("$f"), Durability.None) {
                    kept = this
                    write(FilePosition.Start, "new".toReadBuffer()).fold({ Outcome.Ok }, { Outcome.failed(it) })
                }.fold({ }, { error("$it") })
            val scope = kept!!
            // Another file is opened, which may get the number the kept scope had.
            val other =
                FileChannel.open(
                    d.resolve("other"),
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.READ,
                )
            val said =
                listOf(
                    "write" to scope.write(FilePosition.Start, "LATE".toReadBuffer()).fold({ "ok $it" }, { "$it" }),
                    "truncate" to scope.truncate(com.ditchoom.buffer.ByteCount.ZERO).fold({ "ok" }, { "$it" }),
                    "sync" to scope.sync(Durability.Ordered).fold({ "ok $it" }, { "$it" }),
                    "size" to scope.size().fold({ "ok $it" }, { "$it" }),
                    "close" to scope.close().fold({ "ok" }, { "$it" }),
                )
            val otherSize = other.size()
            other.close()
            println("PROBE E $said f=${text(f)} other=$otherSize fds=${openDescriptors() - before}")
            assertEquals("new", text(f))
            assertEquals(0L, otherSize)
            for ((call, answer) in said.dropLast(1)) check("Closed" in answer) { "$call answered $answer" }
        }

    // ---- F: a group whose bits are fewer than the others' (0604), and a group the user cannot keep --------------------

    @Test
    fun aGroupThatWasShutOutStaysOutWhenTheGroupCannotBeKept() =
        runTest {
            if (!isMac()) return@runTest
            // /private/tmp belongs to the group wheel on a Mac, and a new file takes its directory's group; this user is not in wheel.
            val made = Files.createTempDirectory(Paths.get("/private/tmp"), "review-wheel")
            val old = made.resolve("f")
            Files.write(old, "old".toByteArray())
            val d = dir() // the user's own temporary folder: group staff
            val f = d.resolve("f")
            Files.move(old, f)
            Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw----r--"))
            val was = "${mode(f)} gid=${gid(f)}"
            var whileWritten = ""
            FileSystem.System
                .replace(fp("$f"), Durability.None) {
                    whileWritten = "${mode(Paths.get(this.path.text))} gid=${gid(Paths.get(this.path.text))}"
                    write(FilePosition.Start, "new".toReadBuffer()).fold({ Outcome.Ok }, { Outcome.failed(it) })
                }.fold({ }, { error("$it") })
            val now = "${mode(f)} gid=${gid(f)}"
            println("PROBE F old=[$was] whileWritten=[$whileWritten] new=[$now] dirGid=${gid(d)}")
            // Old: members of the old group (and nobody else but the owner) were refused. The others' bits are cut to what the old group
            // had (nothing), so they are refused now too; the group is not the old one, so its bits are left out.
            assertEquals("rw-------", mode(f), "the access of the new file; the old file was [$was]")
        }

    // ---- G: an access list on the old file --------------------------------------------------------------------------------

    /** Gives [f] a list that its nine bits do not show, or false when this volume or machine keeps none (a counted, said skip). */
    private fun giveList(f: Path): Boolean {
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r--r--"))
        val py =
            "import os,struct;U=0xffffffff;os.setxattr('$f','system.posix_acl_access',struct.pack('<I',2)+b''.join(" +
                "struct.pack('<HHI',t,p,i) for t,p,i in ((1,6,U),(2,6,65534),(4,4,U),(16,6,U),(32,4,U))))"
        val ways =
            if (isMac()) {
                listOf(listOf("/bin/chmod", "+a", "group:everyone deny read", "$f"))
            } else {
                listOf(listOf("setfacl", "-m", "u:nobody:rw", "$f"), listOf("python3", "-c", py))
            }
        return ways.any { way ->
            runCatching { sh(*way.toTypedArray()) }.isSuccess // swallowed-cause-ok: the next way is tried, none is a said skip
        }
    }

    @Test
    fun anAccessListOfTheOldFileIsKeptOrTheReplaceRefused() =
        runTest {
            if (Runtime.version().feature() < 21) {
                // The jar's base classes cannot ask for a list (the foreign calls are the JDK 21 tier): the run says so and goes on.
                println("SKIPPED anAccessListOfTheOldFileIsKeptOrTheReplaceRefused: this JDK is older than 21, whose tier asks for lists")
                return@runTest
            }
            val d = dir()
            val f = d.resolve("f")
            Files.write(f, "old".toByteArray())
            if (!giveList(f)) {
                println("SKIPPED anAccessListOfTheOldFileIsKeptOrTheReplaceRefused: no access list could be given here")
                check(System.getenv("FILE_ACL_LANES") != "required") { "this lane must keep access lists" }
                return@runTest
            }
            check(
                AccessLists.of("$f") == PRESENT,
            ) { "the old file has a list that this JVM cannot see: a JDK before 21 or no foreign calls" }
            var whileWritten = -2
            FileSystem.System
                .replace(fp("$f"), Durability.None) {
                    whileWritten = AccessLists.of(this.path.text)
                    write(FilePosition.Start, "new".toReadBuffer()).fold({ Outcome.Ok }, { Outcome.failed(it) })
                }.fold({ }, { error("$it") })
            assertEquals(PRESENT, whileWritten, "the new file has the list from its creation, before the block runs")
            assertEquals(PRESENT, AccessLists.of("$f"), "the new file keeps the list")
        }

    // ---- J: a name so long that the new file's name is the path itself -------------------------------------------------

    @Test
    fun aLongNameThatEndsInTheSuffixIsNeverWrittenInPlace() =
        runTest {
            val d = dir()
            val f = d.resolve("a".repeat(245) + ".replacing")
            var newFile = ""
            var atPathWhileWritten = false
            FileSystem.System
                .replace(fp("$f"), Durability.None) {
                    newFile = this.path.name
                    atPathWhileWritten = Files.exists(f)
                    write(FilePosition.Start, "new".toReadBuffer()).fold({ Outcome.Ok }, { Outcome.failed(it) })
                }.fold({ }, { error("$it") })
            println("PROBE J sameName=${newFile == f.fileName.toString()} atPathWhileWritten=$atPathWhileWritten")
            assertEquals(false, atPathWhileWritten, "a file at the path before the replace was over")
        }
}
