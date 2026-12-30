---
id: files
title: Files
sidebar_label: Files
---

`com.ditchoom:file` reads and writes files the way the rest of the library reads and writes sockets: every call suspends, blocks no thread of yours and answers an `Outcome`. It
works on JVM, Android, Apple, Linux and Node.js. In a browser every call answers `FileFailure.Unsupported`.

`FileSystem.System` is the machine's own files. Hand it to your code as an argument, so that a test can hand it another one.

## Reading

```kotlin given="path: FilePath"
import com.ditchoom.file.FileSystem
import com.ditchoom.file.System
import com.ditchoom.file.path.FilePath
import com.ditchoom.file.read
import com.ditchoom.file.readWhole
import com.ditchoom.file.reader

val files = FileSystem.System

// A small file, whole, into one buffer that is yours to free.
val config = files.readWhole(path, atMost = 1.MiB).orReturn { return Outcome.failed(it) }

// A large one, in pieces: the same read verbs a socket has.
files.read(path) {
    val lines = reader()
    lines.readEach { println("$remaining bytes") }
    Outcome.Ok
}.orReturn { return Outcome.failed(it) }
```

A file is open only inside its block, so nothing is left to close.

## Writing

There are three ways to write, for three needs:

| Call | Use it to |
|---|---|
| `replace(path, durability) { }` | write a whole new content. Readers see the old file or the new one, never half of one |
| `append(path) { }` | add to the end: a log, a journal. Each `append` lands whole |
| `write(path) { }` | change bytes in the middle |

```kotlin given="path: FilePath, log: FilePath"
import com.ditchoom.file.Durability
import com.ditchoom.file.FilePosition
import com.ditchoom.file.FileSystem
import com.ditchoom.file.System
import com.ditchoom.file.append
import com.ditchoom.file.path.FilePath
import com.ditchoom.file.replace

val files = FileSystem.System
files.replace(path, Durability.OnDisk) { write(at = FilePosition.Start, from = "new content".toReadBuffer()) }
    .orReturn { return Outcome.failed(it) }
files.append(log) { append("started\n".toReadBuffer(), Durability.InSystem) }
    .orReturn { return Outcome.failed(it) }
```

## When is it safe?

A finished write is with the system, which writes it to the disk a little later. `Durability` says how far a call goes before it answers:

- `InSystem`: the system has it. It survives a crash of your app, not a loss of power.
- `Ordered`: it reaches the disk before anything written after it.
- `OnDisk`: the disk said that it has it. It survives a loss of power, and it is slow.

A volume that cannot promise what you asked for answers `FileFailure.NotDurable`. It never says `Ok` and means less.

## Failures

Every failure is a `FileFailure`, and its text says the path: `Failure/File/NotFound(path=/tmp/a)`.

```kotlin given="why: Failure"
import com.ditchoom.file.FileFailure

when (why) {
    is FileFailure.NotFound -> println("no such file")
    is FileFailure.NoSpace -> println("the disk is full")
    is FileFailure -> println("${why.kind}: $why")
    else -> println("$why")   // your block's own failure
}
```

## One program at a time

`files.lock(directory) { }` runs the block while no other process has the same lock, and answers `FileFailure.Locked` at once when one has. The system lets go of it when the process
dies.

## Testing {#testing}

`FakeFileSystem`, from `com.ditchoom:io-testkit`, is a file system in memory:

```kotlin
import com.ditchoom.file.FileFailure
import com.ditchoom.io.testkit.FakeFileSystem
import com.ditchoom.io.testkit.FileCall

@Test
fun aFullDiskIsTold() = runTest {
    val fake = FakeFileSystem()
    fake.failNext(FileCall.Write, FileFailure.Busy)
    val app = fake.system      // the FileSystem to hand to your code
    println("$app, ${fake.syncs}")
}
```

`capacity` makes the disk full after so many bytes, `readOnly` refuses every change, `failNext` fails the next calls of one kind, and `syncs` lists what was asked to be on the disk.
