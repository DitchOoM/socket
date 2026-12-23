package com.ditchoom.benchmark.file

import com.ditchoom.file.Durability

/** What one operation of a row does. */
internal enum class What {
    /** The next chunk of a file, in order, from the start again after the end. */
    Read,

    /** A chunk of a file at a place that follows from the operation's number alone. */
    Random,

    /** The next chunk of a file that exists, overwritten in place. */
    Write,

    /** [GROUP] records of the chunk's size added to a log one by one, then one sync: a message store's loop pass. */
    Each,

    /** The same records in one gather write, then the sync. */
    Gathered,

    /** One record and its sync: a message that is alone in its pass. */
    Lone,

    /** The first bytes of a file to a socket, until the other end has them (native only). */
    ToSocket,

    /** As many bytes from a socket into a file (native only). */
    FromSocket,
}

/** Whether the system has the file's pages before the row starts. */
internal enum class Cache { Hot, Cold }

/**
 * One row of the comparison. It travels to every contender's process as one line of text ([toString] and [parse]), so a contender in any
 * language runs the same thing: `<what> <chunk> <files> <cache> <durability> <operations>`.
 */
internal class Shape(
    val what: What,
    val chunk: Int,
    /** Files worked on at once, one operation in flight on each. */
    val files: Int,
    val cache: Cache,
    val durability: Durability,
    /** All operations, over all files. */
    val ops: Int,
) {
    val isLog: Boolean get() = what == What.Each || what == What.Gathered || what == What.Lone

    val isSocket: Boolean get() = what == What.ToSocket || what == What.FromSocket

    /** Records in one operation of a log row. */
    val group: Int get() = if (what == What.Lone) 1 else GROUP

    val bytesPerOp: Int get() = if (isLog) chunk * group else chunk

    override fun toString(): String = "$what $chunk $files $cache $durability $ops"

    /** Where operation [i] of one file reads or writes. */
    fun placeOf(i: Int): Long {
        val chunks = (fileBytes(files) / chunk).toInt()
        val at = if (what == What.Random) ((i * 2_654_435_761L) and 0xffffffffL) % chunks else (i % chunks).toLong()
        return at * chunk
    }

    companion object {
        fun parse(line: String): Shape {
            val part = line.split(' ')
            return Shape(
                What.valueOf(part[0]),
                part[1].toInt(),
                part[2].toInt(),
                Cache.valueOf(part[3]),
                Durability.valueOf(part[4]),
                part[5].toInt(),
            )
        }
    }
}

/** Records in one group of the log rows that have groups. */
internal const val GROUP = 64

/** The size of each file of a row that works on [files] at once. */
internal fun fileBytes(files: Int): Long = if (files == 1) 64L shl 20 else 4L shl 20

/** The name of file [i] of a row that works on [files] at once. */
internal fun fileName(
    files: Int,
    i: Int,
): String = if (files == 1) "one" else "of-many-$i"
