@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ByteLink
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo

/**
 * A link that reads [from] on and does not write: for replaying what a file holds. [closesFile] says whether closing the
 * link closes the file (a link made over a handle the caller keeps leaves it open). The link's reads end after [length] bytes.
 */
@InternalIoApi
@ExperimentalIoApi
fun ReadScope.link(
    from: FilePosition = FilePosition.Start,
    length: ByteCount = ByteCount.MAX,
    closesFile: Boolean = false,
): ByteLink = FileLink(this, from, length, null, closing(closesFile))

/**
 * A link that reads from [from] and writes from [writeAt], each on its own cursor, so a machine can replay a file and add to
 * the same one. The link's finish makes what it wrote [durability] durable.
 */
@InternalIoApi
@ExperimentalIoApi
fun WriteScope.link(
    from: FilePosition = FilePosition.Start,
    length: ByteCount = ByteCount.MAX,
    writeAt: FilePosition,
    durability: Durability = Durability.None,
    closesFile: Boolean = false,
): ByteLink {
    val file = this
    var at = writeAt
    val sink =
        object : Sink {
            override suspend fun put(bytes: ReadBuffer): Outcome<Unit> {
                val size = bytes.remaining().bytes
                return file.write(at, bytes).fold({
                    at += size
                    Outcome.Ok
                }, { Outcome.failed(it) })
            }

            override suspend fun settle(): Outcome<Unit> = file.sync(durability)
        }
    return FileLink(this, from, length, sink, closing(closesFile))
}

/** A link that only appends: its read is the end at once. The link's finish makes what it appended [durability] durable. */
@InternalIoApi
@ExperimentalIoApi
fun AppendScope.link(
    durability: Durability = Durability.None,
    closesFile: Boolean = false,
): ByteLink {
    val file = this
    val sink =
        object : Sink {
            override suspend fun put(bytes: ReadBuffer): Outcome<Unit> = file.append(bytes).fold({ Outcome.Ok }, { Outcome.failed(it) })

            override suspend fun settle(): Outcome<Unit> = file.sync(durability)
        }
    return FileLink(null, FilePosition.Start, ByteCount.ZERO, sink, closing(closesFile))
}

/** Where a link's bytes go. */
private interface Sink {
    suspend fun put(bytes: ReadBuffer): Outcome<Unit>

    /** The link's send direction ends: what was put is made as durable as the link was asked to. */
    suspend fun settle(): Outcome<Unit>
}

private fun OpenFile.closing(closes: Boolean): suspend () -> Unit = if (closes) ({ close() }) else ({ })

/**
 * A [ByteLink] over a file, so `drive` runs any sans-io machine over it: a protocol's stored frames replayed through the
 * machine that reads its socket, a cached response's headers parsed by the HTTP machine. The reader coroutine reads at the
 * link's cursor straight into the driver's chunk (no copy between) and reports [LinkReads.finished] at the end of the file,
 * which the machine sees as the peer finishing. The writer coroutine writes at the link's own cursor.
 *
 * A direction the handle was not opened for is closed from the start, as a socket's after a half-close: a link over a
 * [ReadScope] has no send direction (a write ends it as [End.WeClosed], its finish has nothing to end), and one over an
 * [AppendScope] has nothing to read (its read is [LinkReads.finished] at once). A failed read or write ends the link as
 * [End.Lost] with a [FileLoss] kind.
 */
private class FileLink(
    private val source: ReadScope?,
    private var readAt: FilePosition,
    length: ByteCount,
    private val sink: Sink?,
    private val closeFile: suspend () -> Unit,
) : ByteLink {
    private var readLeft: Long = length.inWholeBytes

    override val info: LinkInfo get() = LinkInfo.ByteStream

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) {
        val from = source ?: return to.finished()
        if (readLeft <= 0) return to.finished()
        val limit = into.limit()
        if (into.remaining() > readLeft) into.setLimit(into.position() + readLeft.toInt())
        val read =
            try {
                from.read(readAt, into)
            } finally {
                into.setLimit(limit)
            }
        read.fold(
            { got ->
                if (got.isEnd) {
                    to.finished()
                } else {
                    readAt += got.count.bytes
                    readLeft -= got.count
                    to.bytes(got.count)
                }
            },
            { to.ended(End.Lost(FileLoss.ReadFailed)) },
        )
    }

    override suspend fun write(
        segments: List<ReadBuffer>,
        to: LinkWrites,
    ) {
        val out = sink ?: return to.ended(End.WeClosed(EndCode.None))
        for (segment in segments) {
            if (!segment.hasRemaining()) continue
            if (out.put(segment).fold({ false }, { true })) return to.ended(End.Lost(FileLoss.WriteFailed))
        }
        to.written()
    }

    override suspend fun finish(to: LinkWrites) {
        val out = sink ?: return to.written()
        if (out.settle().fold({ false }, { true })) return to.ended(End.Lost(FileLoss.WriteFailed))
        to.written()
    }

    /** A file cannot be told to stop. */
    override fun stop(code: EndCode) = Unit

    /** Closes without making anything durable. */
    override suspend fun abort(code: EndCode) = closeFile()

    override suspend fun close() = closeFile()
}
