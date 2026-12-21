package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool

// What a test reads of a decoded section is its text: a section's regular fields are octets in an arena, and a test compares fields as text.

/** [QpackDecoderDriver.decodeSection] of a section whose fields the test reads as text; the arena is the heap's and given back. */
internal suspend fun QpackDecoderDriver.decodeSection(
    buffer: ReadBuffer,
    streamId: Http3StreamId,
    scratchPool: BufferPool?,
    stream: BlockedSection = BlockedSection.Unwatched,
): List<QpackHeaderField> {
    val section = decodeSection(buffer, streamId, scratchPool, BufferFactory.managed(), stream)
    return section.asList().also { section.release() }
}

/** [QpackDecoder.read] into the heap's memory. */
internal fun QpackDecoder.read(
    section: ReadBuffer,
    scratchPool: BufferPool?,
): QpackSectionRead = read(section, scratchPool, BufferFactory.managed())

/** [QpackDecoder.resume] into the heap's memory. */
internal fun QpackDecoder.resume(
    waited: QpackSectionRead.Blocked,
    section: ReadBuffer,
    scratchPool: BufferPool?,
): QpackSectionRead.Read = resume(waited, section, scratchPool, BufferFactory.managed())

/** The fields of a read section, as text. */
internal val QpackSectionRead.Fields.fields: List<QpackHeaderField> get() = section.asList()

/** [fields] as a received section of the heap's memory: pseudo-header fields as text, the rest copied into an arena. */
internal fun sectionOf(fields: List<QpackHeaderField>): ReceivedSection {
    val builder = SectionBuilder(BufferFactory.managed(), 256, Long.MAX_VALUE)
    for (field in fields) if (field.name.startsWith(':')) builder.addPseudo(field) else builder.addText(field.name, field.value)
    return builder.finish()
}
