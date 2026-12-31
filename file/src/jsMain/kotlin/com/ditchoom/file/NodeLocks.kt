package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.file.path.FilePath
import com.ditchoom.file.path.FilePathParent
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/*
 * Node has no call that locks a file. What it does have:
 *
 * - On a Mac, `open` takes `O_EXLOCK`, which opens and locks in one step: the kernel's own `flock`, ended by the kernel.
 * - On Linux, a Unix socket's file answers whether its owner lives: the kernel refuses a connection to it (ECONNREFUSED) exactly
 *   when no process listens on it any more. That is a proof, which a process id in a file is not (ids are reused, and
 *   mean something else in another container).
 * - Elsewhere, nothing: FileFeature.Locks.
 */

/** `O_EXLOCK` from Apple's `sys/fcntl.h`, which Node names no constant for and passes on. */
private const val O_EXLOCK = 0x20

/** `rw-------`, and `rwx------` for a directory. */
private const val OWNER_ONLY = 384
private const val OWNER_ONLY_DIRECTORY = 448

internal suspend fun nodeLock(path: FilePath): Outcome<FileLock, Failure> {
    val real = call(path) { cb -> fs.realpath.native(path.text, cb) }.fold({ it as String }, { return Outcome.failed(it) })
    val kind = call(path) { cb -> fs.stat(real, cb) }.fold({ kindOf(it) }, { return Outcome.failed(it) })
    val file = lockFileOf(real, kind).fold({ it }, { return Outcome.failed(it) })
    return when (platformName()) {
        "darwin" -> lockOnOpen(path, file)
        "linux" -> OwnerSockets(path, FilePath.of(file.text + ".node").fold({ it }, { return Outcome.failed(it) })).lock()
        else -> Outcome.failed(FileFailure.Unsupported(FileFeature.Locks))
    }
}

/** What a Node call answered: its value, or the error itself, whose name decides here. */
private sealed interface Said {
    class Value(
        val value: dynamic,
    ) : Said

    class Error(
        val error: dynamic,
    ) : Said {
        val name: String get() = errorName(error)
    }
}

private suspend fun ask(start: (cb: dynamic) -> Unit): Said =
    suspendCoroutine { cont ->
        val cb: dynamic = { err: dynamic, value: dynamic ->
            cont.resume(if (err != null && err != undefined) Said.Error(err) else Said.Value(value))
        }
        start(cb)
    }

private fun Said.Error.failure(at: FilePath): Failure = nodeFailure(error, at, ByteCount.ZERO)

private suspend fun lockOnOpen(
    path: FilePath,
    file: FilePath,
): Outcome<FileLock, Failure> {
    val c = fs.constants
    val flags = (c.O_RDWR as Int) or (c.O_CREAT as Int) or (c.O_NONBLOCK as Int) or O_EXLOCK
    val exact: dynamic = js("({bigint: true})")
    while (true) {
        val fd =
            when (val opened = ask { cb -> fs.open(file.text, flags, OWNER_ONLY, cb) }) {
                is Said.Value -> opened.value as Int
                is Said.Error ->
                    return when (opened.name) {
                        "EAGAIN" -> Outcome.failed(FileFailure.Locked(path))
                        "ENOTSUP", "EOPNOTSUPP", "ENOLCK" -> Outcome.failed(FileFailure.Unsupported(FileFeature.VolumeLocks))
                        else -> Outcome.failed(opened.failure(path))
                    }
            }
        val open = ask { cb -> fs.fstat(fd, exact, cb) }
        val named = ask { cb -> fs.stat(file.text, exact, cb) }
        if (open is Said.Value && named is Said.Value && open.value.ino == named.value.ino && open.value.dev == named.value.dev) {
            return Outcome.ok(FileLock(path) { closed(fd, path).fold({ }, { }) })
        }
        // Somebody deleted the file while it was locked: this lock is on a file no one else will find, so make a new one.
        fs.closeSync(fd)
    }
}

/**
 * The owners of one lock on Linux, as numbered Unix sockets in the directory [home]. The owner is the one with the highest number, for
 * as long as its socket listens. To become it: find the highest, have the kernel say that nobody listens on it (a dead socket's
 * file can never live again), and link a socket of one's own, already listening, under the next number, which only one can.
 *
 * Two rules make that hold against owners that come and go in between:
 * - The highest number is never removed, not even on release, so numbers are never used twice.
 * - Whoever linked a number looks again: if there is a higher one, or its own has been cleared away, it was late and starts over.
 *   An owner clears the numbers below its own from the lowest up, so a late one's goes before the one it was compared with.
 */
private class OwnerSockets(
    private val path: FilePath,
    private val home: FilePath,
) {
    private val base = home.text

    private sealed interface Try {
        class Done(
            val outcome: Outcome<FileLock, Failure>,
        ) : Try

        /** Somebody else moved first. */
        object Again : Try
    }

    suspend fun lock(): Outcome<FileLock, Failure> {
        // `fs.statfs` is Node 18.15; without it nothing says which volume this is.
        if (fs.statfs == undefined) return Outcome.failed(FileFailure.Unsupported(FileFeature.Locks))
        val volume =
            when (val beside = home.parent) {
                is FilePathParent.Directory -> beside.path.text
                FilePathParent.Unnamed -> "."
                FilePathParent.NoneAboveRoot -> home.text
            }
        val type = call(path) { cb -> fs.statfs(volume, cb) }.fold({ (it.type as Number).toDouble() }, { return Outcome.failed(it) })
        // On a volume that another machine can mount too, a refused connection says nothing about an owner over there.
        if (type !in LOCAL_VOLUMES) return Outcome.failed(FileFailure.Unsupported(FileFeature.VolumeLocks))
        while (true) {
            val attempt = attempt()
            if (attempt is Try.Done) return attempt.outcome
        }
    }

    /** A step lost to somebody else (the name is taken, or was cleared away) starts over; any other error is the answer. */
    private fun lost(why: Said.Error): Try =
        when (why.name) {
            "EEXIST", "ENOENT" -> Try.Again
            else -> Try.Done(Outcome.failed(why.failure(path)))
        }

    private suspend fun attempt(): Try {
        val made = ask { cb -> fs.mkdir(base, OWNER_ONLY_DIRECTORY, cb) }
        if (made is Said.Error && made.name != "EEXIST") return lost(made)
        val directory =
            when (val opened = ask { cb -> fs.open(base, fs.constants.O_RDONLY, cb) }) {
                is Said.Value -> opened.value as Int
                is Said.Error -> return lost(opened)
            }
        try {
            // A socket's path has room for 107 bytes: reach the sockets through the open directory, however deep it is.
            val sockets = "/proc/self/fd/$directory"
            val top =
                when (val listed = list()) {
                    is Said.Value -> highest(numbersIn(listed.value))
                    is Said.Error -> return lost(listed)
                }
            if (top > 0 && listens("$sockets/$top")) return Try.Done(Outcome.failed(FileFailure.Locked(path)))
            return become(top + 1, sockets)
        } finally {
            fs.closeSync(directory)
        }
    }

    private suspend fun become(
        number: Int,
        sockets: String,
    ): Try {
        val mine = "$base/$number"
        val fresh = "$NEW${js("process.pid")}-${madeSoFar++}"
        val server =
            when (val listening = listenOn("$sockets/$fresh")) {
                is Said.Value -> listening.value
                is Said.Error -> return lost(listening)
            }
        val linked = ask { cb -> fs.link("$base/$fresh", mine, cb) }
        if (linked is Said.Error) {
            // Closing also removes the socket's own name; the linked one is another name of it and stays.
            server.close()
            return lost(linked)
        }
        val listed = list()
        val names = if (listed is Said.Value) numbersIn(listed.value) else emptyList()
        if (highest(names) != number || ask { cb -> fs.lstat(mine, cb) } is Said.Error) {
            server.close()
            ask { cb -> fs.unlink(mine, cb) }
            return if (listed is Said.Error) lost(listed) else Try.Again
        }
        for (old in names.sorted()) if (old < number) ask { cb -> fs.unlink("$base/$old", cb) }
        if (listed is Said.Value) clearFresh(listed.value)
        return Try.Done(Outcome.ok(FileLock(path) { server.close() }))
    }

    private suspend fun list(): Said = ask { cb -> fs.readdir(base, cb) }

    /** Sockets that never got a number, left by processes that died: a live one that loses its name here starts over and finds the owner. */
    private suspend fun clearFresh(names: dynamic) {
        for (i in 0 until (names.length as Int)) {
            val name = names[i] as String
            if (name.startsWith(NEW)) ask { cb -> fs.unlink("$base/$name", cb) }
        }
    }

    private fun numbersIn(names: dynamic): List<Int> =
        List(names.length as Int) { (names[it] as String).toIntOrNull() ?: 0 }
            .filter { it > 0 }

    private fun highest(numbers: List<Int>): Int = numbers.maxOrNull() ?: 0

    /** Whether a process listens on the socket at [socket]. Only the kernel's refusal, or a name that is gone, says that none does. */
    private suspend fun listens(socket: String): Boolean =
        suspendCoroutine { cont ->
            val connection = nodeModule("net").connect(pathOption(socket))
            connection.once("connect") {
                connection.destroy()
                cont.resume(true)
            }
            connection.once("error") { why: dynamic ->
                cont.resume(errorName(why).let { it != "ECONNREFUSED" && it != "ENOENT" })
            }
        }

    /** A server listening on the socket at [socket], which keeps no process alive. */
    private suspend fun listenOn(socket: String): Said =
        suspendCoroutine { cont ->
            val server = nodeModule("net").createServer { connection: dynamic -> connection.destroy() }
            server.once("error") { why: dynamic -> cont.resume(Said.Error(why)) }
            server.listen(pathOption(socket)) {
                server.unref()
                cont.resume(Said.Value(server))
            }
        }

    /** `exclusive`: in a worker of `cluster`, the socket is the worker's own and not one the primary process holds for all of them. */
    private fun pathOption(socket: String): dynamic {
        val options: dynamic = js("({exclusive: true})")
        options.path = socket
        return options
    }

    private companion object {
        /** What the name of a socket without a number begins with. */
        const val NEW = ".new-"

        var madeSoFar = 0

        /**
         * `statfs` types of file systems one machine mounts at a time (`linux/magic.h`): ext2 to ext4, XFS, Btrfs, F2FS, ZFS, bcachefs,
         * tmpfs, and overlayfs, a container's own.
         */
        val LOCAL_VOLUMES: Set<Double> =
            setOf(
                0xEF53.toDouble(),
                0x58465342.toDouble(),
                0x9123683E.toDouble(),
                0xF2F52010.toDouble(),
                0x2FC12FC1.toDouble(),
                0xCA451A4E.toDouble(),
                0x01021994.toDouble(),
                0x794C7630.toDouble(),
            )
    }
}
