@file:OptIn(ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.OsCode
import com.ditchoom.outcome.Outcome
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.CPointerVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.get
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.toCPointer
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import kotlinx.coroutines.runBlocking
import platform.posix.EBADF
import platform.posix.EFBIG
import platform.posix.EINTR
import platform.posix.EIO
import platform.posix.FD_CLOEXEC
import platform.posix.F_SETFD
import platform.posix.O_APPEND
import platform.posix.O_CREAT
import platform.posix.O_WRONLY
import platform.posix.SEEK_END
import platform.posix.SIGKILL
import platform.posix.SIGXFSZ
import platform.posix.SIG_DFL
import platform.posix.SIG_IGN
import platform.posix.close
import platform.posix.dlsym
import platform.posix.dup
import platform.posix.dup2
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.getenv
import platform.posix.kill
import platform.posix.lseek
import platform.posix.open
import platform.posix.pipe
import platform.posix.read
import platform.posix.set_posix_errno
import platform.posix.setenv
import platform.posix.signal
import platform.posix.timeval
import platform.posix.unlink
import platform.posix.unsetenv
import platform.posix.utimes
import platform.posix.waitpid
import platform.posix.write
import kotlin.native.OsFamily
import kotlin.native.Platform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Instant

private typealias Strings = CPointer<CPointerVar<ByteVar>>

private typealias Spawn = CFunction<(CPointer<IntVar>?, CPointer<ByteVar>?, COpaquePointer?, COpaquePointer?, Strings?, Strings?) -> Int>

/** `posix_spawn` and the environment, looked up by name: `platform.posix` carries neither for every Apple target. */
private val spawn: CPointer<Spawn> by lazy { symbol("posix_spawn")!!.reinterpret() }

/** `RTLD_DEFAULT`: 0 on Linux, -2 on Apple. */
private fun symbol(name: String): COpaquePointer? =
    dlsym(if (Platform.osFamily == OsFamily.LINUX) null else (-2L).toCPointer<ByteVar>(), name)

/** `getrlimit` or `setrlimit`, which `platform.posix` lacks on Linux; the limit is two 64-bit numbers, the one in force and the highest. */
private fun limitCall(name: String): CPointer<CFunction<(Int, CPointer<ULongVar>?) -> Int>> = symbol(name)!!.reinterpret()

/** `RLIMIT_FSIZE`, 1 on Linux and Apple. */
private const val FILE_SIZE_LIMIT = 1

private fun environment(): Strings {
    val apple = symbol("_NSGetEnviron")
    val at = if (apple != null) apple.reinterpret<CFunction<() -> COpaquePointer?>>()() else symbol("environ")
    return at!!.reinterpret<CPointerVar<CPointerVar<ByteVar>>>().pointed.value!!
}

private const val CHILD_DIR = "FILE_LOCK_CHILD_DIR"
private const val CHILD_SAYS = "FILE_LOCK_CHILD_SAYS"
private const val CHILD_STAYS = "FILE_LOCK_CHILD_STAYS"

/** The other process of [PosixDurabilityTests]: this program again, asked for this one test, with the lock's directory in its environment. */
class LockChild {
    @Test
    fun holdsTheLockUntilItIsKilled() =
        runBlocking {
            // Run with every other test it is nobody's child, and has nothing to do.
            val dir = getenv(CHILD_DIR)?.toKString() ?: return@runBlocking
            val says = getenv(CHILD_SAYS)!!.toKString().toInt()
            val stays = getenv(CHILD_STAYS)!!.toKString().toInt()
            val fs = FileSystem.System
            val path = FilePath.of(dir).fold({ it }, { error("$it") })
            val first = fs.engine.lock(path).fold<Any>({ it }, { it })
            val second = fs.engine.lock(path).fold<Any>({ it }, { it })
            // What would end a POSIX lock: the lock file opened and closed by somebody else in the process.
            fs.read(FilePath.of("$dir/.lock").fold({ it }, { error("$it") })) { Outcome.Ok }.fold({ }, { error("$it") })
            val line = "$first / $second".encodeToByteArray()
            memScoped {
                val bytes = allocArray<ByteVar>(line.size)
                for (i in line.indices) bytes[i] = line[i]
                write(says, bytes, line.size.convert())
                close(says)
                // The parent never writes: this returns only when the parent is gone without having killed this process.
                read(stays, bytes, 1u.convert())
                Unit
            }
        }
}

/** What only the real system can show: a killed owner, a descriptor whose sync fails, a write the system cuts short. */
class PosixDurabilityTests {
    private val fs = FileSystem.System

    private fun path(text: String): FilePath = FilePath.of(text).fold({ it }, { error("$it") })

    private suspend fun ask(dir: String): Any = fs.engine.lock(path(dir)).fold<Any>({ it }, { it })

    /** Starts the child on [dir] and answers its process id and what it said, once it has said it. */
    private fun child(dir: String): Pair<Int, String> =
        memScoped {
            val ends = allocArray<IntVar>(2)
            check(pipe(ends) == 0)
            // The parent's end is its own alone, so that its death is the end of the child's read.
            val leash = allocArray<IntVar>(2)
            check(pipe(leash) == 0)
            fcntl(leash[1], F_SETFD, FD_CLOEXEC)
            setenv(CHILD_STAYS, leash[0].toString(), 1)
            setenv(CHILD_DIR, dir, 1)
            setenv(CHILD_SAYS, ends[1].toString(), 1)
            val program = Platform.programName ?: error("this program has no name")
            val arguments = allocArray<CPointerVar<ByteVar>>(3)
            arguments[0] = program.cstr.ptr
            arguments[1] = "--ktest_filter=*LockChild*".cstr.ptr
            arguments[2] = null
            val pid = alloc<IntVar>()
            val rc = spawn(pid.ptr, program.cstr.ptr, null, null, arguments, environment())
            unsetenv(CHILD_DIR)
            unsetenv(CHILD_SAYS)
            unsetenv(CHILD_STAYS)
            close(ends[1])
            close(leash[0])
            check(rc == 0) { "posix_spawn: $rc" }
            val room = allocArray<ByteVar>(1024)
            var got = 0
            while (true) {
                val n = read(ends[0], room + got, (1023 - got).convert()).toInt()
                if (n <= 0) break
                got += n
            }
            close(ends[0])
            room[got] = 0
            pid.value to room.toKString()
        }

    private fun killed(pid: Int) =
        memScoped {
            val status = alloc<IntVar>()
            assertEquals(0, kill(pid, SIGKILL))
            assertEquals(pid, waitpid(pid, status.ptr, 0))
        }

    @Test
    fun aLockLastsAsLongAsItsProcessAndEndsWithItsDeath() =
        runBlocking {
            val dir = newTempDir()
            val (pid, said) = child(dir)
            try {
                assertEquals("FileLock(path=$dir) / Failure/FileFailure.Locked(path=$dir)", said)
                assertIs<FileFailure.Locked>(ask(dir))
            } finally {
                killed(pid)
            }
            val mine = assertIs<FileLock>(ask(dir))
            val (other, refused) = child(dir)
            killed(other)
            assertEquals("Failure/FileFailure.Locked(path=$dir) / Failure/FileFailure.Locked(path=$dir)", refused)
            mine.release()
        }

    @Test
    fun aLockFileDeletedByItsHolderMakesRoomForAFreshOne() =
        runBlocking {
            val dir = newTempDir()
            val first = assertIs<FileLock>(ask(dir))
            fs.delete(path("$dir/.lock")).fold({ }, { error("$it") })
            first.release()
            val next = assertIs<FileLock>(ask(dir))
            assertIs<FileFailure.Locked>(ask(dir))
            next.release()
        }

    /** The descriptor the next `open` of this process gets: the lowest free one. */
    private fun nextDescriptor(): Int = dup(0).also { close(it) }

    @Test
    fun afterAFailedSyncNoCallSucceedsThoughTheNextSyncWould() =
        runBlocking {
            val file = "${newTempDir()}/log"
            val fd = nextDescriptor()
            fs
                .append(path(file)) {
                    append("a".toReadBuffer(), Durability.Ordered).fold({ }, { error("$it") })
                    // For one sync the descriptor is a pipe, which no system syncs; then it is the file again.
                    val real = dup(fd)
                    memScoped {
                        val ends = allocArray<IntVar>(2)
                        check(pipe(ends) == 0)
                        dup2(ends[1], fd)
                        close(ends[0])
                        close(ends[1])
                    }
                    val why = sync(Durability.Ordered).fold({ error("a pipe was synced") }, { it })
                    dup2(real, fd)
                    close(real)
                    assertIs<FileFailure.SyncFailed>(why)
                    syncDescriptor(fd, Durability.Ordered, path(file)).fold({ }, { error("the system would sync it now, not $it") })
                    assertSame(why, sync(Durability.Ordered).fold({ error("synced") }, { it }))
                    assertSame(why, append("b".toReadBuffer()).fold({ error("appended") }, { it }))
                    assertSame(why, append(listOf("c".toReadBuffer())).fold({ error("appended") }, { it }))
                    Outcome.Ok
                }.fold({ }, { error("$it") })
            assertEquals(1.bytes, fs.metadata(path(file)).fold({ it.size }, { error("$it") }))
        }

    @Test
    fun aGatherTheSystemCutsShortGoesOnFromTheExactByteAndSaysWhatItStored() =
        runBlocking {
            memScoped {
                val before = allocArray<ULongVar>(2)
                check(limitCall("getrlimit")(FILE_SIZE_LIMIT, before) == 0)
                val oldHandler = signal(SIGXFSZ, SIG_IGN)
                val file = "${newTempDir()}/log"
                val buffers = listOf("abc".toReadBuffer(), "defgh".toReadBuffer(), "ij".toReadBuffer())
                val small = allocArray<ULongVar>(2)
                small[0] = 5u
                small[1] = before[1]
                val why =
                    try {
                        check(limitCall("setrlimit")(FILE_SIZE_LIMIT, small) == 0)
                        fs.append(path(file)) { append(buffers) }.fold({ error("appended past the limit") }, { it })
                    } finally {
                        limitCall("setrlimit")(FILE_SIZE_LIMIT, before)
                        signal(SIGXFSZ, oldHandler)
                    }
                // The first call stored 5 bytes and no more; the second, for the rest, was refused.
                assertEquals(OsCode(EFBIG), assertIs<FileFailure.Os>(why.ofAppend(at = 0L, stored = 5)).code)
                assertEquals(listOf(0, 3, 2), buffers.map { it.remaining() })
                assertEquals(5.bytes, fs.metadata(path(file)).fold({ it.size }, { error("$it") }))
                val rest = fs.append(path(file)) { append(buffers) }.fold({ it.fromStart }, { error("$it") })
                assertEquals(5L, rest)
                assertEquals(10.bytes, fs.metadata(path(file)).fold({ it.size }, { error("$it") }))
            }
        }

    @Test
    fun aCloseThatFailsIsTheAnswerOfABlockThatHadNone() =
        runBlocking {
            val file = path("${newTempDir()}/f")
            // The number the file gets is let go behind the engine's back, so its own close is told that there is no such file open.
            val fd = nextDescriptor()
            val written = fs.write(file) { Outcome.ok(close(fd)) }.fold({ error("closed") }, { it })
            assertEquals(OsCode(EBADF), assertIs<FileFailure.Os>(written).code)
            val appended = fs.append(file) { Outcome.ok(close(fd)) }.fold({ error("closed") }, { it })
            assertEquals(OsCode(EBADF), assertIs<FileFailure.Os>(appended).code)
            val replaced =
                fs
                    .replace(
                        path("${file.text}2"),
                        Durability.InSystem,
                    ) { Outcome.ok(close(fd)) }
                    .fold({ error("closed") }, { it })
            assertEquals(OsCode(EBADF), assertIs<FileFailure.Os>(replaced).code)
            assertIs<FileFailure.NotFound>(fs.metadata(path("${file.text}2")).fold({ error("put in place") }, { it }))
            Unit
        }

    @Test
    fun aDeviceWithoutRoomIsNoSpace() =
        runBlocking {
            // Linux has a device whose every write is ENOSPC.
            val fd = open("/dev/full", O_WRONLY)
            if (fd < 0) return@runBlocking
            close(fd)
            val buffers = listOf("abc".toReadBuffer(), "def".toReadBuffer())
            val why = fs.append(path("/dev/full"), Create.Existing) { append(buffers) }.fold({ error("appended") }, { it })
            assertEquals(0.bytes, assertIs<FileFailure.NoSpace>(why).written)
        }

    /** Its buffers, and an append of six bytes by [other] as soon as the engine looks at one of them with the first bytes in the file. */
    private class Interrupted(
        private val buffers: List<ReadBuffer>,
        private val other: Int,
    ) : AbstractList<ReadBuffer>() {
        private var isOver = false

        override val size get() = buffers.size

        override fun get(index: Int): ReadBuffer {
            if (!isOver && lseek(other, 0, SEEK_END) > 0) {
                isOver = true
                memScoped { write(other, "other!".cstr.ptr, 6u.convert()) }
            }
            return buffers[index]
        }
    }

    @Test
    fun anAppendBySomebodyElseRightAfterOursDoesNotMoveWhereWeSayOursLanded() =
        runBlocking {
            val file = "${newTempDir()}/log"
            val other = open(file, O_WRONLY or O_CREAT or O_APPEND, 420)
            val ours = Interrupted(listOf("ab".toReadBuffer(), "cd".toReadBuffer()), other)
            val landed = fs.append(path(file)) { append(ours) }.fold({ it.fromStart }, { error("$it") })
            close(other)
            assertEquals(10.bytes, fs.metadata(path(file)).fold({ it.size }, { error("$it") }), "the other one wrote")
            assertEquals(0L, landed)
        }

    /** Enough entries with long names that no single system call reads them all. */
    private fun crowded(): String {
        val dir = newTempDir()
        repeat(CROWD) { close(open("$dir/${"x".repeat(200)}$it", O_WRONLY or O_CREAT, 420)) }
        return dir
    }

    @Test
    fun aListingThatBreaksOffIsAFailureAndNotAShortDirectory() =
        runBlocking {
            val dir = crowded()
            val fd = nextDescriptor()
            var seen = 0
            val answer =
                fs.listEach(path(dir)) { _, _ ->
                    // From now on the listing's descriptor is a file, which the system refuses to list.
                    if (seen++ == 0) {
                        val file = open("/dev/null", O_WRONLY)
                        dup2(file, fd)
                        close(file)
                    }
                }
            check(seen in 1 until CROWD) { "the listing did not break off: $seen" }
            assertIs<FileFailure>(answer.fold({ error("answered as complete after $seen of $CROWD") }, { it }))
            Unit
        }

    @Test
    fun anEntryDeletedDuringTheListingIsLeftOut() =
        runBlocking {
            val dir = newTempDir()
            for (name in listOf("a", "b", "c")) close(open("$dir/$name", O_WRONLY or O_CREAT, 420))
            val seen = ArrayList<FileKind>()
            fs
                .listEach(path(dir)) { entry, kind ->
                    seen += kind
                    for (name in listOf("a", "b", "c")) if (name != entry.name) unlink("$dir/$name")
                }.fold({ }, { error("$it") })
            assertEquals(listOf(FileKind.File), seen)
        }

    @Test
    fun afterAFailedSyncAFileOpenToWriteIsNeverDurableAgain() =
        runBlocking {
            val fd = nextDescriptor()
            fs
                .write(path("${newTempDir()}/f")) {
                    write(FilePosition.Start, "a".toReadBuffer()).fold({ }, { error("$it") })
                    val real = dup(fd)
                    memScoped {
                        val ends = allocArray<IntVar>(2)
                        check(pipe(ends) == 0)
                        dup2(ends[1], fd)
                        close(ends[0])
                        close(ends[1])
                    }
                    val why = sync(Durability.OnDisk).fold({ error("a pipe was synced") }, { it })
                    dup2(real, fd)
                    close(real)
                    assertIs<FileFailure.SyncFailed>(why)
                    for (durability in Durability.entries) assertSame(why, sync(durability).fold({ error("synced") }, { it }))
                    assertSame(why, write(FilePosition.Start, "b".toReadBuffer()).fold({ error("written") }, { it }))
                    assertSame(why, truncate(0.bytes).fold({ error("cut") }, { it }))
                    Outcome.Ok
                }.fold({ }, { error("$it") })
        }

    /** `ulimit -f`: by default the system kills a process that writes past it. This test's red is the end of the whole test program. */
    @Test
    fun aWriteThatMeetsTheProcessFileSizeLimitIsAFailureAndNotTheEndOfTheProcess() =
        runBlocking {
            memScoped {
                val before = allocArray<ULongVar>(2)
                check(limitCall("getrlimit")(FILE_SIZE_LIMIT, before) == 0)
                val small = allocArray<ULongVar>(2)
                small[0] = 4u
                small[1] = before[1]
                val oldHandler = signal(SIGXFSZ, SIG_DFL)
                val own = FileSystem(PosixFileEngine(newPosixLane()))
                val why =
                    try {
                        check(limitCall("setrlimit")(FILE_SIZE_LIMIT, small) == 0)
                        own
                            .write(
                                path("${newTempDir()}/f"),
                            ) { write(FilePosition.Start, "0123456789".toReadBuffer()) }
                            .fold({ error("written") }, { it })
                    } finally {
                        limitCall("setrlimit")(FILE_SIZE_LIMIT, before)
                        signal(SIGXFSZ, oldHandler)
                    }
                assertEquals(OsCode(EFBIG), assertIs<FileFailure.Os>(why).code)
            }
        }

    @Test
    fun aCallThatASignalInterruptedIsMadeAgainAndNoOther() {
        var calls = 0
        val answer =
            uninterrupted {
                set_posix_errno(if (calls++ < 2) EINTR else EIO)
                -1
            }
        assertEquals(listOf(-1, 3, EIO), listOf(answer, calls, errno))
    }

    @Test
    fun theTimeOfAChangeIsNotCutToSeconds() =
        runBlocking {
            val file = "${newTempDir()}/f"
            close(open(file, O_WRONLY or O_CREAT, 420))
            memScoped {
                val times = allocArray<timeval>(2)
                for (i in 0..1) {
                    times[i].tv_sec = 1_700_000_000
                    times[i].tv_usec = 123_456
                }
                check(utimes(file, times) == 0)
            }
            assertEquals(
                Instant.fromEpochSeconds(1_700_000_000, 123_456_000),
                fs.metadata(path(file)).fold({ it.modified }, { error("$it") }),
            )
        }

    private companion object {
        const val CROWD = 2_000
    }
}
