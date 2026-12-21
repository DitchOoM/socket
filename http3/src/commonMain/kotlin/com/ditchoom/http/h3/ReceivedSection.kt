package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.MalformedTextException
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.buffer.writeText
import com.ditchoom.http.Huffman

/**
 * A decoded field section as HTTP/3 holds it: the pseudo-header fields as text (a few, short: `:status` is one static-table entry)
 * and every regular field in one arena of the connection's buffer factory, its value as the octets that came off the wire.
 * No String is made of a regular field's value. [release] gives the arena back: once, by whoever holds the section last.
 */
internal class ReceivedSection(
    /** The pseudo-header fields, in wire order. */
    val pseudo: List<QpackHeaderField>,
    /** The regular fields, in wire order, valid until [release]. */
    val fields: H3Fields,
    /** Where the pseudo-header fields stood among the regular ones on the wire. */
    val order: PseudoOrder,
) {
    /** Gives the arena back to its factory. */
    fun release() = fields.release()

    /** Every field as text, in wire order: a String is made of each value, for the paths that read text (rare, off the hot path). */
    fun asList(): List<QpackHeaderField> {
        val out = ArrayList<QpackHeaderField>(pseudo.size + fields.size)
        val regular = regularAsList()
        when (order) {
            PseudoOrder.AllFirst -> {
                out.addAll(pseudo)
                out.addAll(regular)
            }
            is PseudoOrder.Interleaved -> {
                var next = 0
                for (i in pseudo.indices) {
                    while (next < order.regularBefore[i]) out.add(regular[next++])
                    out.add(pseudo[i])
                }
                while (next < regular.size) out.add(regular[next++])
            }
        }
        return out
    }

    /** The regular fields as text. */
    fun regularAsList(): List<QpackHeaderField> {
        val out = ArrayList<QpackHeaderField>(fields.size)
        for (i in 0 until fields.size) {
            val view = fields.value(i)
            out.add(QpackHeaderField(fields.name(i).text, view.readText(view.remaining(), Utf8.Lenient)))
        }
        return out
    }

    /** [block]'s answer, or its failure after the arena is given back: for a step that may refuse the section. */
    inline fun <T> releasingOnFailure(block: () -> T): T =
        try {
            block()
        } catch (t: Throwable) {
            release()
            throw t
        }

    /** The value of the pseudo-header [name], or [absent]'s answer. */
    inline fun <R> pseudoValue(
        name: String,
        found: (String) -> R,
        absent: () -> R,
    ): R {
        for (i in pseudo.indices) if (pseudo[i].name == name) return found(pseudo[i].value)
        return absent()
    }
}

/** Where a section's pseudo-header fields stood among its regular fields (RFC 9114 §4.3: all before them, in a valid message). */
internal sealed interface PseudoOrder {
    /** Every pseudo-header field came before the first regular one. */
    data object AllFirst : PseudoOrder

    /** Some pseudo-header field followed a regular one: [regularBefore] is, for each pseudo-header field, how many regular fields preceded it. */
    class Interleaved(
        val regularBefore: IntArray,
    ) : PseudoOrder

    /** The pseudo-header field [index] followed a regular field, which RFC 9114 §4.3 forbids. */
    fun isLate(index: Int): Boolean = this is Interleaved && regularBefore[index] > 0
}

/**
 * Builds a [ReceivedSection] as a field section decodes: each regular field's value is copied (raw, from a table entry) or
 * Huffman-decoded straight into one arena of [factory], so no String is made of it. The arena is sized from the section's
 * encoded length (a Huffman string decodes to at most 8/5 of its length) and grows only when table references expand past
 * it. [left] is what the section may still hold (RFC 9114 §4.2.2); a field past it ends the decode with [FieldSectionOverrun]
 * before its value is copied. One decode at a time; [abandon] if it fails, so the arena is not lost.
 */
internal class SectionBuilder(
    private val factory: BufferFactory,
    private val sectionOctets: Int,
    limit: Long,
) {
    var left: Long = limit
        private set

    private val pseudo = ArrayList<QpackHeaderField>(PSEUDO_FIELDS)
    private var names: Array<String> = NO_NAMES
    private var spans = IntArray(0)
    private var count = 0

    // For each pseudo-header field, the regular fields before it: kept only once one follows a regular field (the rare, malformed case).
    private var regularBefore = NO_INTS

    // A section with no regular field never allocates one: until the first value this is the shared zero-capacity arena.
    private var arena: PlatformBuffer = EMPTY_ARENA

    /** A pseudo-header [field] (a static or dynamic entry, or a literal whose value was read as text). */
    fun addPseudo(field: QpackHeaderField) {
        charge(Utf8.Lenient.size(field.name).toLong() + Utf8.Lenient.size(field.value))
        if (count > 0 && regularBefore === NO_INTS) regularBefore = IntArray(maxOf(PSEUDO_FIELDS, pseudo.size + 1))
        if (regularBefore !== NO_INTS) {
            if (pseudo.size == regularBefore.size) regularBefore = regularBefore.copyOf(pseudo.size * 2)
            regularBefore[pseudo.size] = count
        }
        pseudo.add(field)
    }

    /** The regular field [name] with the text [value] of a table entry, copied into the arena. */
    fun addText(
        name: String,
        value: String,
    ) {
        val octets = Utf8.Lenient.size(value)
        charge(Utf8.Lenient.size(name).toLong() + octets)
        ensure(octets)
        arena.writeText(value, Utf8.Lenient)
        close(name)
    }

    /** The regular field [name] whose value is the next [length] raw octets of [source], which it holds. */
    fun addRaw(
        name: String,
        source: ReadBuffer,
        length: Int,
    ) {
        ensure(length)
        val from = source.position()
        val start = arena.position()
        for (i in 0 until length) arena[start + i] = source[from + i]
        arena.position(start + length)
        source.position(from + length)
        // A value that is not UTF-8 is refused before the field is charged against the section's size, as a value decoded to text was.
        requireUtf8(start, from)
        charge(Utf8.Lenient.size(name).toLong() + length)
        close(name)
    }

    /** The regular field [name] whose value is the next [length] Huffman-coded octets of [source], which it holds. */
    fun addHuffman(
        name: String,
        source: ReadBuffer,
        length: Int,
    ) {
        // At most floor(bits / 5) octets come out.
        ensure(length * 8 / MIN_CODE_BITS + 1)
        val from = source.position()
        val start = arena.position()
        val written = Huffman.decode(source, from, from + length, arena)
        if (written < 0) {
            throw DecodeException(
                fieldPath = "QpackFieldSection.value",
                bufferPosition = from,
                expected = "a Huffman string without the EOS symbol, padded with at most 7 one bits",
                actual = "another $length byte(s)",
            )
        }
        source.position(from + length)
        requireUtf8(start, 0)
        charge(Utf8.Lenient.size(name).toLong() + written)
        close(name)
    }

    /** The section, its fields as decoded; the builder is spent. */
    fun finish(): ReceivedSection {
        if (count == 0) {
            abandon()
            return ReceivedSection(pseudo, H3Fields.None, PseudoOrder.AllFirst)
        }
        arena.resetForRead()
        val order = if (regularBefore === NO_INTS) PseudoOrder.AllFirst else PseudoOrder.Interleaved(regularBefore.copyOf(pseudo.size))
        return ReceivedSection(pseudo, H3Fields.Held(names, spans, count, arena), order)
    }

    /** Gives the arena back: the decode ended without a section. */
    fun abandon() {
        if (arena !== EMPTY_ARENA) arena.freeIfNeeded()
        arena = EMPTY_ARENA
    }

    private fun charge(octets: Long) {
        left -= octets + QPACK_ENTRY_OVERHEAD
        if (left < 0) throw FieldSectionOverrun()
    }

    /** Makes room for [extra] more octets in the arena. */
    private fun ensure(extra: Int) {
        if (arena.limit() - arena.position() >= extra) return
        val used = arena.position()
        val first = arena === EMPTY_ARENA
        val capacity = maxOf(used + extra, if (first) sectionOctets * 8 / MIN_CODE_BITS + 1 else arena.capacity * 2)
        val grown = factory.allocate(capacity.bytes)
        if (!first) {
            arena.resetForRead()
            grown.write(arena)
            arena.freeIfNeeded()
        }
        arena = grown
    }

    /**
     * The octets just written from [start] are well-formed UTF-8, as a value decoded to text had to be; [reportedAt] is the position
     * the refusal names (where a raw value began in the section, or 0 for one a Huffman string decoded to).
     */
    private fun requireUtf8(
        start: Int,
        reportedAt: Int,
    ) {
        val end = arena.position()
        if (isWellFormedUtf8(arena, start, end)) return
        val view = arena.slice(start, end - start)
        try {
            view.readText(end - start, Utf8.Strict)
        } catch (e: MalformedTextException) {
            val detail =
                when (e) {
                    is MalformedTextException.IllFormedBytes -> "ill-formed UTF-8 at byte offset ${e.byteOffset}"
                    is MalformedTextException.UnpairedSurrogate -> "unpaired surrogate at UTF-16 index ${e.charIndex}"
                }
            throw DecodeException(
                fieldPath = "QpackFieldSection.value",
                bufferPosition = reportedAt,
                expected = "well-formed UTF-8",
                actual = detail,
                cause = e,
            )
        } finally {
            view.freeIfNeeded()
        }
        throw DecodeException(
            fieldPath = "QpackFieldSection.value",
            bufferPosition = reportedAt,
            expected = "well-formed UTF-8",
            actual = "ill-formed UTF-8 in a field value",
        )
    }

    /** Ends the field [name] whose value is what the arena holds past the previous field's. */
    private fun close(name: String) {
        if (count == names.size) {
            val grown = maxOf(FIELDS_AT_FIRST, count * 2)
            val old = names
            names = Array(grown) { if (it < count) old[it] else "" }
            spans = spans.copyOf(grown * 2)
        }
        val end = arena.position()
        spans[count * 2] = if (count == 0) 0 else spans[count * 2 - 1]
        spans[count * 2 + 1] = end
        names[count] = name
        count++
    }

    private companion object {
        val NO_NAMES = emptyArray<String>()
        const val PSEUDO_FIELDS = 4
        const val FIELDS_AT_FIRST = 8
        val NO_INTS = IntArray(0)

        /** Shortest Huffman code length, which bounds the octets a Huffman string decodes to. */
        const val MIN_CODE_BITS = 5

        val EMPTY_ARENA: PlatformBuffer = BufferFactory.managed().allocate(0.bytes)
    }
}

/** The octets at `[from, to)` are well-formed UTF-8 (RFC 3629): no overlong form, no surrogate, nothing past U+10FFFF. */
internal fun isWellFormedUtf8(
    octets: ReadBuffer,
    from: Int,
    to: Int,
): Boolean {
    var i = from
    while (i < to) {
        val b = octets[i].toInt() and 0xFF
        val extra: Int
        val min: Int
        var code: Int
        when {
            b < 0x80 -> {
                i++
                continue
            }
            b in 0xC2..0xDF -> {
                extra = 1
                min = 0x80
                code = b and 0x1F
            }
            b in 0xE0..0xEF -> {
                extra = 2
                min = 0x800
                code = b and 0x0F
            }
            b in 0xF0..0xF4 -> {
                extra = 3
                min = 0x10000
                code = b and 0x07
            }
            else -> return false
        }
        if (i + extra >= to) return false
        for (k in 1..extra) {
            val c = octets[i + k].toInt() and 0xFF
            if (c and 0xC0 != 0x80) return false
            code = (code shl 6) or (c and 0x3F)
        }
        if (code < min || code > 0x10FFFF || code in 0xD800..0xDFFF) return false
        i += extra + 1
    }
    return true
}
