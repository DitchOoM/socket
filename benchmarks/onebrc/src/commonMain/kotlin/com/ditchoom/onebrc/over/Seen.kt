package com.ditchoom.onebrc.over

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.text.readFixedDecimalTenths
import com.ditchoom.file.FilePosition
import com.ditchoom.file.FileSystem
import com.ditchoom.file.ReadScope
import com.ditchoom.file.path.FilePath
import com.ditchoom.file.read
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

// The challenge as a user would write it with the public API: a first program, not a fast one.

/** What the lines of one station come to, in tenths of a degree. */
class Seen {
    var min = Int.MAX_VALUE
    var max = Int.MIN_VALUE
    var sum = 0L
    var count = 0L

    fun add(tenths: Int) {
        min = minOf(min, tenths)
        max = maxOf(max, tenths)
        sum += tenths
        count++
    }

    fun add(other: Seen) {
        min = minOf(min, other.min)
        max = maxOf(max, other.max)
        sum += other.sum
        count += other.count
    }
}

suspend fun stations(
    fs: FileSystem,
    path: FilePath,
    parts: Int,
): Outcome<Map<String, Seen>, Failure> =
    fs.read(path) {
        val size = size().fold({ it.inWholeBytes }, { return@read Outcome.failed(it) })
        val all = HashMap<String, Seen>()
        coroutineScope {
            List(parts) { part ->
                async(Dispatchers.Default) {
                    val seen = HashMap<String, Seen>()
                    eachLine(size * part / parts, size * (part + 1) / parts) { line ->
                        val name = line.readText(line.indexOf(';'.code.toByte()))
                        line.readByte()
                        seen.getOrPut(name) { Seen() }.add(line.readFixedDecimalTenths(line.remaining()))
                    }
                    seen
                }
            }.awaitAll()
        }.forEach { part -> part.forEach { (name, seen) -> all.getOrPut(name) { Seen() }.add(seen) } }
        Outcome.ok(all)
    }

/**
 * Every line that begins from [from] until [until], as a buffer that ends where the line does. None of the libraries has this, and it is
 * most of the program: where a range begins and ends, the line a read cuts in two, and the last line.
 */
private suspend inline fun ReadScope.eachLine(
    from: Long,
    until: Long,
    each: (PlatformBuffer) -> Unit,
) {
    val buffer = BufferFactory.deterministic().allocate(256.KiB)
    try {
        // One byte early: a line begins at `from` when the byte before it ends one.
        var at = maxOf(from - 1, 0L)
        var isInside = from == 0L
        while (at < until) {
            buffer.position(0)
            buffer.setLimit(buffer.capacity)
            val got = read(FilePosition.Start + at.bytes, buffer).fold({ it.count }, { error("$it") })
            if (got == 0) return
            var begin = 0
            while (true) {
                buffer.setLimit(got)
                buffer.position(begin)
                val length = buffer.indexOf('\n'.code.toByte())
                if (length < 0) break
                if (isInside) {
                    if (at + begin >= until) return
                    buffer.setLimit(begin + length)
                    each(buffer)
                }
                isInside = true
                begin += length + 1
            }
            check(begin > 0) { "a line longer than the buffer, or a file that does not end with one" }
            at += begin
        }
    } finally {
        buffer.freeIfNeeded()
    }
}
