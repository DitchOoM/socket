@file:OptIn(ExperimentalSansIoApi::class, InternalIoApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.ByteLink
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.Extent
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LinkReads
import com.ditchoom.io.LinkWrites
import com.ditchoom.io.Portion
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.asEnd

/**
 * A link that reads [from] on and does not write: for replaying what a file holds. The link's reads end after [extent]. It is
 * good for the scope's block: after the block its reads end as [End.WeClosed], as a socket's do after its own close.
 */
@InternalIoApi
@ExperimentalIoApi
fun ReadScope.link(
    from: FilePosition = FilePosition.Start,
    extent: Extent = Extent.ToEnd,
): ByteLink = FileLink(Reach(this, from, extent), from, extent, null)

/**
 * A link that reads from [from] and writes from [writeAt], each on its own cursor, so a machine can replay a file and add to
 * the same one. The link's finish makes what it wrote [durability] durable.
 */
@InternalIoApi
@ExperimentalIoApi
fun WriteScope.link(
    from: FilePosition = FilePosition.Start,
    extent: Extent = Extent.ToEnd,
    writeAt: FilePosition,
    durability: Durability = Durability.InSystem,
): ByteLink {
    val file = this
    var at = writeAt
    val sink =
        object : Sink {
            override suspend fun put(bytes: ReadBuffer): Outcome<Unit, Failure> {
                val size = bytes.remaining().bytes
                return file.write(at, bytes).fold({
                    at += size
                    Outcome.Ok
                }, { Outcome.failed(it) })
            }

            override suspend fun settle(): Outcome<Unit, Failure> = file.sync(durability).fold({ Outcome.Ok }, { Outcome.failed(it) })
        }
    return FileLink(Reach(this, from, extent), from, extent, sink)
}

/** A link that only appends: its read is the end at once. The link's finish makes what it appended [durability] durable. */
@InternalIoApi
@ExperimentalIoApi
fun AppendScope.link(durability: Durability = Durability.InSystem): ByteLink {
    val file = this
    val sink =
        object : Sink {
            override suspend fun put(bytes: ReadBuffer): Outcome<Unit, Failure> =
                file.append(bytes).fold({ Outcome.Ok }, { Outcome.failed(it) })

            override suspend fun settle(): Outcome<Unit, Failure> = file.sync(durability).fold({ Outcome.Ok }, { Outcome.failed(it) })
        }
    return FileLink(null, FilePosition.Start, Extent.Bytes(ByteCount.ZERO), sink)
}

/** Where a link's bytes go. */
private interface Sink {
    suspend fun put(bytes: ReadBuffer): Outcome<Unit, Failure>

    /** The link's send direction ends: what was put is made as durable as the link was asked to. */
    suspend fun settle(): Outcome<Unit, Failure>
}

/**
 * A [ByteLink] over a file, so `drive` runs any sans-io machine over it: a protocol's stored frames replayed through the
 * machine that reads its socket, a cached response's headers parsed by the HTTP machine. The reader coroutine reads at the
 * link's cursor straight into the driver's chunk (no copy between) and reports [LinkReads.finished] at the end of the file,
 * which the machine sees as the peer finishing. The writer coroutine writes at the link's own cursor.
 *
 * A direction the handle was not opened for is closed from the start, as a socket's after a half-close: a link over a
 * [ReadScope] has no send direction (a write ends it as [End.WeClosed], its finish has nothing to end), and one over an
 * [AppendScope] has nothing to read (its read is [LinkReads.finished] at once). A failed read or write, and a file cut while it is
 * read, end the link as [End.Lost] with a [FileLoss] kind, and the failure as its [cause][End.Lost.cause].
 */
private class FileLink(
    private val source: Reach?,
    private var readAt: FilePosition,
    extent: Extent,
    private val sink: Sink?,
) : ByteLink {
    private var readLeft: Long = if (extent is Extent.Bytes) extent.count.inWholeBytes else Long.MAX_VALUE

    override val info: LinkInfo get() = LinkInfo.ByteStream

    override suspend fun read(
        into: WriteBuffer,
        to: LinkReads,
    ) {
        val from = source ?: return to.finished()
        if (readLeft <= 0) return to.finished()
        val limit = into.limit()
        from.look()
        if (into.remaining() > readLeft) into.setLimit(into.position() + readLeft.toInt())
        val room = into.remaining()
        val read =
            try {
                from.file.read(readAt, into)
            } finally {
                into.setLimit(limit)
            }
        read.fold(
            { got ->
                if (got.isEnd) {
                    val end = from.endAt(readAt)
                    if (end === End.PeerFinished) to.finished() else to.ended(end)
                } else {
                    if (got.count == room) from.isFurther()
                    readAt += got.count.bytes
                    readLeft -= got.count
                    to.bytes(got.count)
                }
            },
            { to.ended(endOf(it, FileLoss.ReadFailed)) },
        )
    }

    override suspend fun write(
        portion: Portion,
        to: LinkWrites,
    ) {
        val out = sink ?: return to.ended(End.WeClosed(EndCode.None))
        for (segment in portion.segments) {
            if (!segment.hasRemaining()) continue
            out.put(segment).fold({ }, { return to.ended(endOf(it, FileLoss.WriteFailed)) })
        }
        to.written()
    }

    override suspend fun finish(to: LinkWrites) {
        val out = sink ?: return to.written()
        out.settle().fold({ to.written() }, { to.ended(endOf(it, FileLoss.WriteFailed)) })
    }

    /** The end a call that failed with [why] makes: ours after the scope's block, else a loss that has the failure as its cause. */
    private fun endOf(
        why: Failure,
        kind: LossKind,
    ): End = if (why === FileFailure.Closed) End.WeClosed(EndCode.None) else why.asEnd(kind)

    /** A file cannot be told to stop. */
    override fun stop(code: EndCode) = Unit

    /** The scope owns the file, so closing the link closes nothing. */
    override suspend fun abort(code: EndCode) = Unit

    override suspend fun close() = Unit
}
