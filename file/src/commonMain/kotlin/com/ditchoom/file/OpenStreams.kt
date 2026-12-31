@file:OptIn(InternalIoApi::class, ExperimentalIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.file

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The streams over one open file that may hold memory. Nobody closes a [FileReader], and its block may leave bytes of it unread, so what it holds
 * goes back when the file is closed ([end]). A stream that came to its end holding nothing is taken out before ([left]): a file that stays open
 * for long keeps no stream that is done.
 */
internal class OpenStreams {
    private sealed interface Streams {
        class Open(
            val readers: List<FileReader>,
        ) : Streams

        object Over : Streams
    }

    private val streams = AtomicReference<Streams>(NONE)

    /** How many streams the end of the file would end. */
    val size: Int
        get() =
            when (val now = streams.load()) {
                is Streams.Open -> now.readers.size
                Streams.Over -> 0
            }

    /** [reader] is about to take memory; one that comes after the end is ended at once. */
    fun began(reader: FileReader) {
        while (true) {
            when (val now = streams.load()) {
                is Streams.Open -> if (streams.compareAndSet(now, Streams.Open(now.readers + reader))) return
                Streams.Over -> return reader.end()
            }
        }
    }

    fun left(reader: FileReader) {
        while (true) {
            when (val now = streams.load()) {
                is Streams.Open -> if (streams.compareAndSet(now, Streams.Open(now.readers - reader))) return
                Streams.Over -> return
            }
        }
    }

    /** The file is closed: every stream ends as closed by us, and what it holds goes back, now or when the read that runs is over. */
    fun end() {
        val before = streams.exchange(Streams.Over)
        if (before is Streams.Open) before.readers.forEach(FileReader::end)
    }

    private companion object {
        val NONE = Streams.Open(emptyList())
    }
}

/** An open file that ends the streams over it. */
internal interface EndsStreams {
    val streams: OpenStreams
}

/** [file] as its block sees it: the engine's own scope, with the [streams] that end when it is closed. */
internal class BlockReads(
    val file: ReadScope,
) : ReadScope by file,
    EndsStreams {
    override val streams = OpenStreams()

    @InternalIoApi
    override suspend fun close(): Outcome<Unit, Failure> {
        streams.end()
        return file.close()
    }
}

/** As [BlockReads], for a file open to write. */
internal class BlockWrites(
    val file: WriteScope,
) : WriteScope by file,
    EndsStreams {
    override val streams = OpenStreams()

    @InternalIoApi
    override suspend fun close(): Outcome<Unit, Failure> {
        streams.end()
        return file.close()
    }
}
