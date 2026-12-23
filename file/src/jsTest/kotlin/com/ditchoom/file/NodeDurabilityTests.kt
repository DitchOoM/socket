@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.OsCode
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Instant

private val environment: dynamic get() = js("process.env")

private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

private suspend fun ask(dir: String): LockAnswer = FileSystem.System.lock(path(dir)).fold({ it }, { error("$it") })

private fun freshDir(): String = js("require('fs').mkdtempSync(require('path').join(require('os').tmpdir(), 'file-durable-'))") as String

/** The other process of [NodeDurabilityTests]: this test run again, asked for this one test, with the lock's directory in its environment. */
class NodeLockChild {
    @Test
    fun holdsTheLockUntilItIsKilled() =
        runTest {
            // Run with every other test it is nobody's child, and has nothing to do.
            val dir = environment.FILE_LOCK_CHILD_DIR
            if (dir == undefined) return@runTest
            val first = ask(dir as String)
            val second = ask(dir)
            // Descriptor 3 is the parent's: a test reporter rewrites what goes to stdout. Without its parent the child ends by itself.
            val process: dynamic = js("process")
            process.stdin.on("end") { process.exit() }
            process.stdin.resume()
            fs.writeSync(3, "$first / $second\n")
            awaitCancellation()
        }
}

/** What only real processes and Node's own `fs`, made to misbehave for one call, can show. */
class NodeDurabilityTests {
    private class Child(
        val process: dynamic,
        val said: String,
    ) {
        suspend fun kill() =
            suspendCoroutine { cont ->
                process.once("exit") { cont.resume(Unit) }
                process.kill("SIGKILL")
            }
    }

    private suspend fun child(dir: String): Child =
        suspendCoroutine { cont ->
            val options: dynamic = js("({stdio: ['pipe', 'ignore', 'inherit', 'pipe']})")
            options.env = js("Object.assign({}, process.env)")
            options.env.FILE_LOCK_CHILD_DIR = dir
            // The test runner empties process.argv, so the child's is written out: mocha, this compiled test file, one test of it.
            val arguments =
                js("[require.resolve('mocha/bin/mocha.js'), __filename, '--timeout', '0', '--grep', 'holdsTheLockUntilItIsKilled']")
            val process = nodeModule("child_process").spawn(js("process.execPath"), arguments, options)
            var text = ""
            process.stdio[3].setEncoding("utf8")
            process.stdio[3].on("data") { chunk: dynamic ->
                text += chunk as String
                if (text.endsWith("\n")) cont.resume(Child(process, text.trimEnd()))
            }
        }

    @Test
    fun aLockLastsAsLongAsItsProcessAndEndsWithItsDeath() =
        runTest {
            val dir = freshDir()
            val first = child(dir)
            try {
                assertEquals("LockAnswer.Held(FileLock(path=$dir)) / LockAnswer.HeldByAnother", first.said)
                assertSame(LockAnswer.HeldByAnother, ask(dir))
            } finally {
                first.kill()
            }
            val mine = assertIs<LockAnswer.Held>(ask(dir)).lock
            val refused = child(dir)
            refused.kill()
            assertEquals("LockAnswer.HeldByAnother / LockAnswer.HeldByAnother", refused.said)
            mine.release()
            assertIs<LockAnswer.Held>(ask(dir)).lock.release()
        }

    /** Holds the first call of `fs`'s [name] that [picks] its first arguments, before it runs, until the answer is completed. */
    private suspend fun <T> holding(
        name: String,
        picks: (dynamic) -> Boolean,
        block: suspend (arrived: CompletableDeferred<Unit>, go: CompletableDeferred<Unit>) -> T,
    ): T {
        val arrived = CompletableDeferred<Unit>()
        val go = CompletableDeferred<Unit>()
        val real = fs[name]
        var taken = 0
        fs[name] = { a: dynamic, b: dynamic, cb: dynamic ->
            if (taken == 0 && picks(b)) {
                taken++
                arrived.complete(Unit)
                go.invokeOnCompletion { real.call(fs, a, b, cb) }
            } else {
                real.call(fs, a, b, cb)
            }
        }
        try {
            return block(arrived, go)
        } finally {
            fs[name] = real
        }
    }

    @Test
    fun oneWhoFoundTheOwnerDeadLongAgoDoesNotBecomeASecondOwner() =
        runTest {
            // The numbered sockets are the Linux way; a Mac has a lock of its own.
            if (platformName() != "linux") return@runTest
            val dir = freshDir()
            assertIs<LockAnswer.Held>(ask(dir)).lock.release()
            holding("link", { (it as String).endsWith("/2") }) { arrived, go ->
                // It saw number 1 dead and is about to become number 2.
                val late = async { ask(dir) }
                arrived.await()
                val home = "$dir/.lock.node"
                val fresh = (fs.readdirSync(home) as Array<String>).single { it.startsWith(".new-") }
                fs.linkSync("$home/$fresh", "$home/kept")
                // Meanwhile somebody is number 2 and leaves, and the next, number 3, clears 1 and 2 away.
                assertIs<LockAnswer.Held>(ask(dir)).lock.release()
                val owner = assertIs<LockAnswer.Held>(ask(dir)).lock
                assertEquals(listOf("3"), (fs.readdirSync("$dir/.lock.node") as Array<String>).filter { it.toIntOrNull() != null })
                // Number 3 cleared the late one's socket too. Put back, it is one the late one made only after that, and its link will succeed.
                fs.renameSync("$home/kept", "$home/$fresh")
                go.complete(Unit)
                assertSame(LockAnswer.HeldByAnother, late.await(), "it must see number 3 and give up number 2")
                assertSame(LockAnswer.HeldByAnother, ask(dir))
                owner.release()
            }
            assertIs<LockAnswer.Held>(ask(dir)).lock.release()
        }

    @Test
    fun aLockFileDeletedWhileItIsBeingLockedDoesNotMakeTwoOwners() =
        runTest {
            if (platformName() != "darwin") return@runTest
            val dir = freshDir()
            holding("fstat", { it.bigint == true }) { arrived, go ->
                val first = async { ask(dir) }
                // The file is open and locked, and its owner has not looked yet whether it is still the one others will find.
                arrived.await()
                fs.unlinkSync("$dir/.lock")
                fs.writeFileSync("$dir/.lock", "")
                go.complete(Unit)
                val lock = assertIs<LockAnswer.Held>(first.await()).lock
                assertSame(LockAnswer.HeldByAnother, ask(dir))
                lock.release()
            }
        }

    @Test
    fun whatADeadProcessLeftHalfwayIsNoOwner() =
        runTest {
            if (platformName() != "linux") return@runTest
            val dir = freshDir()
            // It died after it made the directory, after its socket got a first name, after files of any other kind.
            fs.mkdirSync("$dir/.lock.node")
            fs.writeFileSync("$dir/.lock.node/.new-1-0", "")
            fs.writeFileSync("$dir/.lock.node/7", "")
            fs.writeFileSync("$dir/.lock.node/notes", "")
            val lock = assertIs<LockAnswer.Held>(ask(dir)).lock
            assertEquals(listOf("8", "notes"), (fs.readdirSync("$dir/.lock.node") as Array<String>).sorted())
            lock.release()
        }

    @Test
    fun aVolumeThatIsNotLocalOnLinuxIsRefused() =
        runTest {
            if (platformName() != "linux") return@runTest
            val real = fs.statfs
            fs.statfs = { at: dynamic, cb: dynamic -> real.call(fs, at) { why: dynamic, said: dynamic -> cb(why, js("({type: 0x6969})")) } }
            try {
                assertEquals(LockProblem.Volume, assertIs<LockAnswer.Unsupported>(ask(freshDir())).why)
            } finally {
                fs.statfs = real
            }
        }

    @Test
    fun afterAFailedSyncNoCallSucceedsThoughTheNextSyncWould() =
        runTest {
            val file = path("${freshDir()}/log")
            val real = fs.fdatasync
            var calls = 0
            fs.fdatasync = { fd: dynamic, cb: dynamic ->
                if (calls++ == 0) cb(js("Object.assign(new Error('EIO'), {code: 'EIO', errno: -5})")) else real.call(fs, fd, cb)
            }
            try {
                FileSystem.System
                    .append(file) {
                        val first = append("a".toReadBuffer(), Durability.Ordered).fold({ error("synced") }, { it })
                        assertIs<FileFailure.SyncFailed>(first.ofAppend(at = 0L, stored = 1))
                        assertIs<FileFailure.SyncFailed>(sync(Durability.Ordered).fold({ error("synced") }, { it }))
                        assertIs<FileFailure.SyncFailed>(append(listOf("b".toReadBuffer())).fold({ error("appended") }, { it }))
                        Outcome.Ok
                    }.fold({ }, { error("$it") })
            } finally {
                fs.fdatasync = real
            }
            assertEquals(1, calls, "the system is not asked again")
        }

    @Test
    fun aCloseThatFailsIsTheAnswerOfABlockThatHadNone() =
        runTest {
            val file = path("${freshDir()}/f")
            val real = fs.close
            var fails = false
            fs.close = { fd: dynamic, cb: dynamic ->
                real.call(fs, fd) { cb(if (fails) js("Object.assign(new Error('EIO'), {code: 'EIO', errno: -5})") else null) }
            }
            try {
                val why =
                    FileSystem.System
                        .write(file) {
                            fails = true
                            Outcome.Ok
                        }.fold({ error("closed") }, { it })
                assertEquals(OsCode(5), assertIs<FileFailure.Os>(why).code)
            } finally {
                fs.close = real
            }
        }

    /** A call after which the file is longer and nobody knows where: what was stored is told all the same. */
    @Test
    fun anAppendTheSystemEndsInTheMiddleSaysWhatItStored() =
        runTest {
            val file = path("${freshDir()}/log")
            val real = fs.writev
            var calls = 0
            fs.writev = { fd: dynamic, views: dynamic, cb: dynamic ->
                val some: dynamic = js("[]")
                some.push(views[0])
                if (calls++ ==
                    0
                ) {
                    real.call(fs, fd, some, cb)
                } else {
                    cb(js("Object.assign(new Error('ENOSPC'), {code: 'ENOSPC', errno: -28})"))
                }
            }
            try {
                val why =
                    FileSystem.System
                        .append(file) { append(listOf("ab".toReadBuffer(), "cd".toReadBuffer())) }
                        .fold({ error("appended") }, { it })
                assertEquals(2.bytes, assertIs<FileFailure.NoSpace>(why.ofAppend(at = 0L, stored = 2)).written)
            } finally {
                fs.writev = real
            }
        }

    @Test
    fun aGatherTheSystemCutsShortIsFinishedFromTheExactByte() =
        runTest {
            val real = fs.writev
            for (step in 1..9) {
                val file = path("${freshDir()}/log")
                var calls = 0
                // One buffer of at most `step` bytes a call.
                fs.writev = { fd: dynamic, views: dynamic, cb: dynamic ->
                    calls++
                    val some: dynamic = js("[]")
                    some.push(views[0].subarray(0, step))
                    real.call(fs, fd, some, cb)
                }
                try {
                    FileSystem.System
                        .append(file) { append(listOf("ab".toReadBuffer(), "cdefg".toReadBuffer(), "hi".toReadBuffer())) }
                        .fold({ assertEquals(0L, it.fromStart) }, { error("$it") })
                } finally {
                    fs.writev = real
                }
                assertEquals("abcdefghi", fs.readFileSync(file.text, "utf8") as String)
                assertEquals(listOf(2, 5, 2).sumOf { (it + step - 1) / step }, calls)
            }
        }

    @Test
    fun anAppendBySomebodyElseRightAfterOursDoesNotMoveWhereWeSayOursLanded() =
        runTest {
            val file = path("${freshDir()}/log")
            fs.writeFileSync(file.text, "head")
            val real = fs.writev
            fs.writev = { fd: dynamic, views: dynamic, cb: dynamic ->
                real.call(fs, fd, views) { why: dynamic, stored: dynamic ->
                    fs.appendFileSync(file.text, "other!")
                    cb(why, stored)
                }
            }
            try {
                FileSystem.System
                    .append(file) {
                        assertEquals(4L, append(listOf("ab".toReadBuffer(), "cd".toReadBuffer())).fold({ it.fromStart }, { error("$it") }))
                        assertEquals(14L, append("XY".toReadBuffer()).fold({ it.fromStart }, { error("$it") }))
                        Outcome.Ok
                    }.fold({ }, { error("$it") })
            } finally {
                fs.writev = real
            }
            assertEquals("headabcdother!XYother!", fs.readFileSync(file.text, "utf8") as String)
        }

    @Test
    fun afterAFailedSyncAFileOpenToWriteIsNeverDurableAgain() =
        runTest {
            val real = fs.fsync
            var calls = 0
            fs.fsync = { _: dynamic, cb: dynamic ->
                calls++
                cb(js("Object.assign(new Error('EIO'), {code: 'EIO', errno: -5})"))
            }
            try {
                FileSystem.System
                    .write(path("${freshDir()}/f")) {
                        assertIs<FileFailure.SyncFailed>(sync(Durability.Flushed).fold({ error("synced") }, { it }))
                        for (durability in Durability.entries) {
                            assertIs<FileFailure.SyncFailed>(sync(durability).fold({ error("synced") }, { it }))
                        }
                        assertIs<FileFailure.SyncFailed>(write(FilePosition.Start, "b".toReadBuffer()).fold({ error("written") }, { it }))
                        assertIs<FileFailure.SyncFailed>(truncate(0.bytes).fold({ error("cut") }, { it }))
                        Outcome.Ok
                    }.fold({ }, { error("$it") })
            } finally {
                fs.fsync = real
            }
            assertEquals(1, calls, "the system is not asked again")
        }

    private fun failure(name: String): dynamic {
        val why: dynamic = js("new Error('scripted')")
        why.code = name
        why.errno = if (name == "EINTR") -4 else -2
        return why
    }

    @Test
    fun aReadThatASignalInterruptedIsMadeAgain() =
        runTest {
            val file = "${freshDir()}/f"
            fs.writeFileSync(file, "abc")
            val real = fs.read
            var calls = 0
            fs.read = { fd: dynamic, view: dynamic, from: dynamic, count: dynamic, at: dynamic, cb: dynamic ->
                if (calls++ == 0) cb(failure("EINTR")) else real.call(fs, fd, view, from, count, at, cb)
            }
            try {
                val into = BufferFactory.Default.allocate(3.bytes)
                FileSystem.System
                    .read(path(file)) { read(FilePosition.Start, into) }
                    .fold({ assertEquals(3, it.count) }, { error("$it") })
            } finally {
                fs.read = real
            }
        }

    /** On a volume without kinds Node looks at each entry, and fails its whole call for one that was deleted meanwhile. */
    @Test
    fun aListingNodeGivesUpForOneDeletedEntryIsMadeWithoutIt() =
        runTest {
            val dir = freshDir()
            fs.writeFileSync("$dir/a", "")
            fs.mkdirSync("$dir/b")
            val real = fs.readdir
            fs.readdir = { at: dynamic, options: dynamic, cb: dynamic ->
                if (cb == undefined) {
                    real.call(fs, at) { why: dynamic, names: dynamic ->
                        names.push("deleted")
                        options(why, names)
                    }
                } else {
                    cb(failure("ENOENT"))
                }
            }
            val seen = HashMap<String, FileKind>()
            try {
                FileSystem.System.listEach(path(dir)) { entry, kind -> seen[entry.name] = kind }.fold({ }, { error("$it") })
            } finally {
                fs.readdir = real
            }
            assertEquals(mapOf("a" to FileKind.File, "b" to FileKind.Directory), seen)
            assertIs<FileFailure.NotFound>(FileSystem.System.listEach(path("$dir/none")) { _, _ -> }.fold({ error("listed") }, { it }))
        }

    @Test
    fun theTimeOfAChangeIsNotCutToMilliseconds() =
        runTest {
            val file = "${freshDir()}/f"
            fs.writeFileSync(file, "")
            fs.utimesSync(file, 1_700_000_000.123456, 1_700_000_000.123456)
            val nanos = js("String(require('fs').statSync(file, {bigint: true}).mtimeNs)") as String
            assertEquals(
                Instant.fromEpochSeconds(0, nanos.toLong()),
                FileSystem.System.metadata(path(file)).fold({ it.modified }, { error("$it") }),
            )
        }
}
