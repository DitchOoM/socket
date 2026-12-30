// Third-party notice: THIRD_PARTY_NOTICES/ietf-rfc.md
// Copied by hand from the IETF RFC code components named here: RFC 7541 (HPACK) Appendix A, the static table (compiled into the published artifact).
// Code components of an RFC are under the Revised BSD licence (IETF Trust Legal Provisions s.4); the RFC text around them is not copied.
package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.BodyBound
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.FieldLengths
import com.ditchoom.http.FieldNames
import com.ditchoom.http.FieldRules
import com.ditchoom.http.FieldVerdict
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.Huffman
import com.ditchoom.http.MessageShape
import com.ditchoom.http.NameCase
import com.ditchoom.http.NamedFields
import com.ditchoom.http.PrefixedInteger
import com.ditchoom.http.Pseudo
import com.ditchoom.http.PseudoRules
import com.ditchoom.http.PseudoSeen
import com.ditchoom.http.PseudoVerdict
import com.ditchoom.http.Syntax
import com.ditchoom.http.copyField
import com.ditchoom.http.latin1Of
import com.ditchoom.http.valueBytes
import com.ditchoom.http.viewOf
import com.ditchoom.sansio.FieldIndexOutOfRange
import com.ditchoom.sansio.FieldName
import com.ditchoom.sansio.Fields

/** The HPACK static table (RFC 7541 Appendix A), 1-based: index 0 is unused. */
internal object HpackStatic {
    const val SIZE = 61

    val names: Array<String> =
        arrayOf(
            "",
            ":authority",
            ":method",
            ":method",
            ":path",
            ":path",
            ":scheme",
            ":scheme",
            ":status",
            ":status",
            ":status",
            ":status",
            ":status",
            ":status",
            ":status",
            "accept-charset",
            "accept-encoding",
            "accept-language",
            "accept-ranges",
            "accept",
            "access-control-allow-origin",
            "age",
            "allow",
            "authorization",
            "cache-control",
            "content-disposition",
            "content-encoding",
            "content-language",
            "content-length",
            "content-location",
            "content-range",
            "content-type",
            "cookie",
            "date",
            "etag",
            "expect",
            "expires",
            "from",
            "host",
            "if-match",
            "if-modified-since",
            "if-none-match",
            "if-range",
            "if-unmodified-since",
            "last-modified",
            "link",
            "location",
            "max-forwards",
            "proxy-authenticate",
            "proxy-authorization",
            "range",
            "referer",
            "refresh",
            "retry-after",
            "server",
            "set-cookie",
            "strict-transport-security",
            "transfer-encoding",
            "user-agent",
            "vary",
            "via",
            "www-authenticate",
        )

    val values: Array<String> =
        arrayOf(
            "",
            "",
            "GET",
            "POST",
            "/",
            "/index.html",
            "http",
            "https",
            "200",
            "204",
            "206",
            "304",
            "400",
            "404",
            "500",
            "",
            "gzip, deflate",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
            "",
        )

    // The first static index of each well-known name, by FieldNames id; 0 when the name is not in the table.
    private val indexById: IntArray =
        IntArray(FieldNames.count).also { table ->
            for (i in SIZE downTo 15) {
                val id = FieldNames.idOf(FieldNames.of(names[i]))
                if (id >= 0) table[id] = i
            }
        }

    fun indexOfName(id: Int): Int = if (id < 0) 0 else indexById[id]

    /** The well-known id of each static entry's name (-1 for pseudo-fields), so a decoder never hashes them. */
    val nameIds: IntArray =
        IntArray(SIZE + 1) {
            if (it == 0 ||
                names[it].startsWith(":")
            ) {
                -1
            } else {
                FieldNames.idOf(FieldNames.of(names[it]))
            }
        }

    const val AUTHORITY = 1
    const val METHOD_GET = 2
    const val METHOD_POST = 3
    const val PATH_ROOT = 4
    const val SCHEME_HTTP = 6
    const val SCHEME_HTTPS = 7
    const val PATH = 4
    const val METHOD = 2
    const val SCHEME = 6
    const val STATUS = 8
    const val STATUS_200 = 8
    const val STATUS_204 = 9
    const val STATUS_206 = 10
    const val STATUS_304 = 11
    const val STATUS_400 = 12
    const val STATUS_404 = 13
    const val STATUS_500 = 14
}

/**
 * The HPACK dynamic table (RFC 7541 §2.3.2, §4): entries' octets in one store, oldest first, with each entry's offsets in
 * rings. Inserting evicts from the oldest end; the store is compacted in place when the end is reached, so nothing is
 * allocated after construction.
 */
internal class DynamicTable(
    /** The most [maxSize] may be set to. */
    val capacity: Int,
    factory: BufferFactory,
) {
    // RFC 7541 §4.2: the table starts at the protocol's 4096; only a size update in the block moves it.
    var maxSize = minOf(capacity, INITIAL)
        private set
    var size = 0
        private set
    var count = 0
        private set

    val store: PlatformBuffer = factory.allocate((maxOf(64, capacity * 2)).bytes)

    /** The connection ended: the table's memory goes back to the factory it came from. */
    fun release() = store.freeNativeMemory()

    private val slots = capacity / ENTRY_OVERHEAD + 1
    private val starts = IntArray(slots)
    private val nameLengths = IntArray(slots)
    private val valueLengths = IntArray(slots)
    private val ids = IntArray(slots)
    private var oldest = 0
    private var end = 0

    /** Ring position of the entry with dynamic index [index] (1 = newest). */
    private fun slotOf(index: Int): Int = wrap(oldest + count - index)

    // A ring position from one in [0, 2 * slots): a compare, not a division (an integer divide on every lookup cost the
    // decoder 5% of its time).
    private fun wrap(position: Int): Int = if (position >= slots) position - slots else position

    fun nameStart(index: Int): Int = starts[slotOf(index)]

    fun nameEnd(index: Int): Int {
        val s = slotOf(index)
        return starts[s] + nameLengths[s]
    }

    fun valueStart(index: Int): Int = nameEnd(index)

    /** The well-known id of the entry's name, or -1. */
    fun id(index: Int): Int = ids[slotOf(index)]

    fun valueEnd(index: Int): Int {
        val s = slotOf(index)
        return starts[s] + nameLengths[s] + valueLengths[s]
    }

    fun resize(newMax: Int) {
        maxSize = minOf(newMax, capacity) // the store and the rings are sized for [capacity]: never past it
        while (size > maxSize) evict()
    }

    /** Adds the entry whose name is `[ns, ne)` and value `[vs, ve)` of [source]; an entry larger than the table empties it. */
    fun add(
        source: ReadBuffer,
        ns: Int,
        ne: Int,
        vs: Int,
        ve: Int,
        id: Int,
    ) {
        val nameLength = ne - ns
        val valueLength = ve - vs
        val entrySize = nameLength + valueLength + ENTRY_OVERHEAD
        if (entrySize > maxSize) {
            while (count > 0) evict()
            return
        }
        while (size + entrySize > maxSize) evict()
        val bytes = nameLength + valueLength
        if (end + bytes > store.capacity) compact()
        for (i in 0 until nameLength) store[end + i] = source[ns + i]
        for (i in 0 until valueLength) store[end + nameLength + i] = source[vs + i]
        val slot = wrap(oldest + count)
        starts[slot] = end
        nameLengths[slot] = nameLength
        valueLengths[slot] = valueLength
        ids[slot] = id
        end += bytes
        count++
        size += entrySize
    }

    private fun evict() {
        size -= nameLengths[oldest] + valueLengths[oldest] + ENTRY_OVERHEAD
        oldest = wrap(oldest + 1)
        count--
        if (count == 0) end = 0
    }

    // Moves the live entries to the start of the store. They take at most maxSize octets, half the store.
    private fun compact() {
        var to = 0
        for (k in 0 until count) {
            val slot = wrap(oldest + k)
            val from = starts[slot]
            val length = nameLengths[slot] + valueLengths[slot]
            if (from != to) for (i in 0 until length) store[to + i] = store[from + i]
            starts[slot] = to
            to += length
        }
        end = to
    }

    companion object {
        const val ENTRY_OVERHEAD = 32
        const val INITIAL = 4096
    }
}

/**
 * The field section a decoder last read, as offsets into its arena: no string unless a name is not well known and is
 * asked for. Valid until the decoder's next block.
 */
@ExperimentalHttpApi
internal class DecodedFields(
    maxFields: Int,
) : NamedFields {
    var arena: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    var count = 0
    private var ids = IntArray(minOf(16, maxFields))
    private var nameStarts = IntArray(ids.size)
    private var nameEnds = IntArray(ids.size)
    private var valueStarts = IntArray(ids.size)
    private var valueEnds = IntArray(ids.size)
    private val maxFields = maxFields

    override val size: Int get() = count

    override fun name(index: Int): FieldName {
        requireIndex(index)
        val id = ids[index]
        return if (id >= 0) FieldNames.byId(id) else FieldName(latin1Of(arena, nameStarts[index], nameEnds[index]))
    }

    override fun value(index: Int): ReadBuffer {
        requireIndex(index)
        return viewOf(arena, valueStarts[index], valueEnds[index])
    }

    override fun nameIs(
        index: Int,
        name: FieldName,
    ): Boolean {
        requireIndex(index)
        val id = ids[index]
        if (id >= 0) return FieldNames.byId(id).text.equals(name.text, ignoreCase = true)
        val text = name.text
        val from = nameStarts[index]
        if (text.length != nameEnds[index] - from) return false
        for (i in text.indices) if (Syntax.lower(arena[from + i].toInt() and 0xFF) != Syntax.lower(text[i].code)) return false
        return true
    }

    override fun octets(index: Int): Int {
        val id = ids[index]
        val name = if (id >= 0) FieldNames.byId(id).text.length else nameEnds[index] - nameStarts[index]
        return name + valueEnds[index] - valueStarts[index]
    }

    override fun copyTo(
        index: Int,
        to: WriteBuffer,
    ): FieldLengths {
        requireIndex(index)
        val id = ids[index]
        val from = valueStarts[index]
        val until = valueEnds[index]
        return if (id >= 0) {
            copyField(FieldNames.byId(id).text, arena, from, until, to)
        } else {
            copyField(arena, nameStarts[index], nameEnds[index], from, until, to)
        }
    }

    fun id(index: Int): Int = ids[index]

    fun valueStart(index: Int): Int = valueStarts[index]

    fun valueEnd(index: Int): Int = valueEnds[index]

    /** Whether one more field fits under the field-count bound. */
    fun hasRoom(): Boolean = count < maxFields

    fun add(
        id: Int,
        ns: Int,
        ne: Int,
        vs: Int,
        ve: Int,
    ) {
        if (count == ids.size) grow()
        ids[count] = id
        nameStarts[count] = ns
        nameEnds[count] = ne
        valueStarts[count] = vs
        valueEnds[count] = ve
        count++
    }

    override fun toString(): String = "Fields(size=$count)"

    private fun requireIndex(index: Int) {
        if (index !in 0 until count) throw FieldIndexOutOfRange(index, count)
    }

    private fun grow() {
        val n = minOf(ids.size * 2, maxFields)
        ids = ids.copyOf(n)
        nameStarts = nameStarts.copyOf(n)
        nameEnds = nameEnds.copyOf(n)
        valueStarts = valueStarts.copyOf(n)
        valueEnds = valueEnds.copyOf(n)
    }
}

/**
 * Decodes HPACK field sections (RFC 7541) into an arena it owns, checking each field against RFC 9113 §8.2–§8.3 as it
 * goes. One per connection; allocation-free after construction. A block is always decoded whole, even when a field is
 * malformed, so the dynamic table stays in step with the encoder's.
 */
internal class HpackDecoder(
    tableCapacity: Int,
    limits: HeadLimits,
    factory: BufferFactory,
    /**
     * [Owed.Yes] for a server: a section over the list size or the field count is decoded to its end all the same (the table must follow the
     * encoder's: RFC 9113 §4.3) with its fields dropped, and [decode] answers [TOO_LARGE] for the 431 (RFC 9113 §10.5.1). [Owed.No]: it
     * stops at the bound with [OVERRUN]. A section of [DROPPED_TIMES] times the list size is stopped with [OVERRUN] for a server too.
     */
    private val discards: Owed = Owed.No,
    /** What a recording of the connection is told of each block. */
    private val blocks: BlocksRead = BlocksRead.Off,
) {
    val table = DynamicTable(tableCapacity, factory)

    /** The most the next size update may set: what this side advertised (and, until acknowledged, what it had before). */
    var sizeLimit = tableCapacity

    private val listLimit = limits.maxHeadBytes.toIntClamped()

    /** The list size at which a section that is only decoded for the table ends the connection: the work on it is no larger. */
    private val dropLimit = listLimit * DROPPED_TIMES
    private val arena: PlatformBuffer = factory.allocate(limits.maxHeadBytes)

    /** The connection ended: the table's and the arena's memory goes back to the factory it came from. */
    fun release() {
        table.release()
        arena.freeNativeMemory()
    }

    val fields = DecodedFields(limits.maxFields).also { it.arena = arena }

    /** The `:status` of the last block, or [NO_STATUS]. */
    var status = NO_STATUS
        private set

    /** The first rule of RFC 9113 §8 the last block broke, or null-free [NO_RULE]. */
    var malformed: Int = NO_RULE
        private set

    private var listSize = 0L

    // Past the bound with [discards]: nothing more of the section is kept, only decoded.
    private var overflowed = Owed.No

    /** The size of the list of the last section, by RFC 9113 §6.5.2 (octets of names and values, and 32 for each field), when it passed [listBound] or ended. */
    val listBytes: Long get() = listSize

    /** The bound it is held to. */
    val listBound: Long get() = listLimit.toLong()

    // The pseudo-fields the section has shown, and where each one's value sits in the arena (a request's: RFC 9113 §8.3.1).
    private var seen = PseudoSeen.None
    private val pseudoFrom = IntArray(PSEUDOS)
    private val pseudoTo = IntArray(PSEUDOS)

    /** Whether the last request block carried [pseudo]. */
    fun hasPseudo(pseudo: Pseudo): Boolean = seen.has(pseudo)

    /** Where the value of the request pseudo-field [pseudo] of the last block starts in [arena] (see [fields]). */
    fun pseudoStart(pseudo: Pseudo): Int = pseudoFrom[pseudo.ordinal]

    /** Where that value ends. */
    fun pseudoEnd(pseudo: Pseudo): Int = pseudoTo[pseudo.ordinal]

    /** The Content-Length of the section just decoded: [BodyBound.None] when absent, [BodyBound.Invalid] when invalid or contradictory. */
    fun contentLength(): BodyBound {
        var bound = BodyBound.None
        for (i in 0 until fields.size) {
            if (fields.id(i) != CONTENT_LENGTH) continue
            bound = bound.declare(fields.arena, fields.valueStart(i), fields.valueEnd(i))
            if (bound.isInvalid) return bound
        }
        return bound
    }

    /**
     * Decodes the block at `[from, to)` of [block] (read by index). [kind] is [RESPONSE], [REQUEST] or [TRAILERS]: which
     * pseudo-fields are allowed. Answers [OK], [OVERRUN] (the section passed the list-size or field-count bound), or an
     * [R] number of a COMPRESSION_ERROR.
     */
    fun decode(
        block: ReadBuffer,
        from: Int,
        to: Int,
        kind: Int,
    ): Int {
        if (blocks !is BlocksRead.On) return read(block, from, to, kind)
        blocks.begin(from)
        val answer = read(block, from, to, kind)
        blocks.decoded(block, from, to, arena, if (answer == OK) Owed.Yes else Owed.No)
        return answer
    }

    // Where the octets of the string last read start and end, as far as the block goes, and whether they are in Huffman code.
    private var stringFrom = 0
    private var stringTo = 0
    private var stringHuffman = Owed.No

    /** A string was read, or could not be ([read] is negative): the value of the field whose name is at `[ns, ne)` of the arena, or a name. */
    private fun tellString(
        on: BlocksRead.On,
        read: Long,
        secret: Owed,
        start: Int,
    ) {
        when {
            secret == Owed.No -> on.read(stringTo)
            read >= 0 -> on.secret(stringFrom, stringTo, start, arena.position(), stringHuffman)
            read.toInt() == STRING_NO_ROOM -> on.noRoom(stringFrom, stringHuffman)
            -read.toInt() - 1 == Rule.HPACK_HUFFMAN -> on.invalid(stringFrom)
            else -> on.cut(stringFrom)
        }
    }

    private fun read(
        block: ReadBuffer,
        from: Int,
        to: Int,
        kind: Int,
    ): Int {
        arena.position(0)
        arena.setLimit(arena.capacity)
        fields.count = 0
        status = NO_STATUS
        malformed = NO_RULE
        listSize = 0
        overflowed = Owed.No
        seen = PseudoSeen.None
        var regular = false
        var at = from
        var first = true
        while (at < to) {
            val b = block[at].toInt() and 0xFF
            val start = at
            // Past the bound nothing is kept: each field is read into the arena's start, which the next one overwrites.
            if (overflowed == Owed.Yes) arena.position(0)
            when {
                b and 0x80 != 0 -> {
                    val r = PrefixedInteger.read(block, at, to, 7)
                    if (r < 0) return Rule.HPACK_TRUNCATED
                    at += PrefixedInteger.octets(r)
                    val index = PrefixedInteger.value(r)
                    if (blocks is BlocksRead.On) blocks.read(at)
                    if (index == 0) return Rule.HPACK_INDEX
                    if (index > HpackStatic.SIZE + table.count) return Rule.HPACK_INDEX
                    if (overflowed == Owed.Yes) {
                        // An indexed field changes no table: nothing to keep.
                        first = false
                        continue
                    }
                    val ns = arena.position()
                    if (!copyName(index)) {
                        if (discards == Owed.No) return OVERRUN
                        overflowed = Owed.Yes
                        first = false
                        continue
                    }
                    val ne = arena.position()
                    if (!copyValue(index)) {
                        if (discards == Owed.No) return OVERRUN
                        overflowed = Owed.Yes
                        first = false
                        continue
                    }
                    val step = emit(ns, ne, ne, arena.position(), kind, regular, idOfIndex(index))
                    if (step == STEP_OVERRUN) {
                        if (discards == Owed.No) return OVERRUN
                        overflowed = Owed.Yes
                    }
                    if (step == STEP_REGULAR) regular = true
                }
                b and 0xE0 == 0x20 -> {
                    // Dynamic table size update: only at the start of a block (RFC 7541 §4.2).
                    if (!first) return Rule.HPACK_TABLE_SIZE
                    val r = PrefixedInteger.read(block, at, to, 5)
                    if (r < 0) return Rule.HPACK_TRUNCATED
                    at += PrefixedInteger.octets(r)
                    val size = PrefixedInteger.value(r)
                    if (blocks is BlocksRead.On) blocks.read(at)
                    if (size > sizeLimit) return Rule.HPACK_TABLE_SIZE
                    table.resize(size)
                    continue
                }
                else -> {
                    // Literal: with incremental indexing (01), without (0000) or never indexed (0001).
                    val indexing = b and 0xC0 == 0x40
                    val prefix = if (indexing) 6 else 4
                    val r = PrefixedInteger.read(block, at, to, prefix)
                    if (r < 0) return Rule.HPACK_TRUNCATED
                    at += PrefixedInteger.octets(r)
                    val nameIndex = PrefixedInteger.value(r)
                    val ns = arena.position()
                    if (blocks is BlocksRead.On) blocks.read(at)
                    if (nameIndex == 0) {
                        val read = readString(block, at, to)
                        if (blocks is BlocksRead.On) tellString(blocks, read, Owed.No, ns)
                        if (read < 0) {
                            // No room for the name in what is left of the arena: the section is over the bound; read it again in a clear arena.
                            if (read.toInt() == STRING_NO_ROOM && discards == Owed.Yes && overflowed == Owed.No) {
                                overflowed = Owed.Yes
                                at = start
                                continue
                            }
                            return read.toInt().let { if (it == STRING_NO_ROOM) OVERRUN else -it - 1 }
                        }
                        at = read.toInt()
                    } else {
                        if (nameIndex > HpackStatic.SIZE + table.count) return Rule.HPACK_INDEX
                        if (!copyName(nameIndex)) {
                            if (discards == Owed.No || overflowed == Owed.Yes) return OVERRUN
                            overflowed = Owed.Yes
                            at = start
                            continue
                        }
                    }
                    val ne = arena.position()
                    val id = if (nameIndex == 0) FieldNames.idOf(arena, ns, ne) else idOfIndex(nameIndex)
                    val read = readString(block, at, to)
                    if (blocks is BlocksRead.On) {
                        tellString(blocks, read, if (blocks.hiding.hides(arena, ns, ne)) Owed.Yes else Owed.No, ne)
                    }
                    if (read < 0) {
                        if (read.toInt() == STRING_NO_ROOM && discards == Owed.Yes && overflowed == Owed.No) {
                            overflowed = Owed.Yes
                            at = start
                            continue
                        }
                        return read.toInt().let { if (it == STRING_NO_ROOM) OVERRUN else -it - 1 }
                    }
                    at = read.toInt()
                    val ve = arena.position()
                    if (indexing) table.add(arena, ns, ne, ne, ve, id)
                    val step = emit(ns, ne, ne, ve, kind, regular, id)
                    if (step == STEP_OVERRUN) {
                        if (discards == Owed.No) return OVERRUN
                        if (listSize > dropLimit) return OVERRUN
                        overflowed = Owed.Yes
                    }
                    if (step == STEP_REGULAR) regular = true
                }
            }
            first = false
        }
        if (overflowed == Owed.Yes) {
            fields.count = 0
            return TOO_LARGE
        }
        if (kind == RESPONSE && status == NO_STATUS && malformed == NO_RULE) malformed = Rule.MALFORMED_STATUS
        if (kind == REQUEST && malformed == NO_RULE) checkRequest()
        return OK
    }

    // RFC 9113 §8.3.1, §8.5 and RFC 8441 §4: the pseudo-fields a request carried make a request.
    private fun checkRequest() {
        val connect = seen.has(Pseudo.Method) && octetsAre(pseudoFrom[Pseudo.Method.ordinal], pseudoTo[Pseudo.Method.ordinal], "CONNECT")
        val extended = seen.has(Pseudo.Protocol)
        if (extended && !connect) return markMalformed(Rule.MALFORMED_FIELDS)
        if (PseudoRules.checkRequestSet(seen, connect && !extended) !== PseudoVerdict.Accepted) return markMalformed(Rule.MALFORMED_FIELDS)
        if (seen.has(Pseudo.Path)) {
            val from = pseudoFrom[Pseudo.Path.ordinal]
            val to = pseudoTo[Pseudo.Path.ordinal]
            val web = PseudoRules.isWebScheme(arena, pseudoFrom[Pseudo.Scheme.ordinal], pseudoTo[Pseudo.Scheme.ordinal])
            if (PseudoRules.checkPath(from == to, web) !== PseudoVerdict.Accepted) return markMalformed(Rule.MALFORMED_FIELDS)
            // A target is never empty here (RequestTarget holds no empty text): a scheme other than http(s) names its path too.
            if (from == to) return markMalformed(Rule.MALFORMED_FIELDS)
            for (i in from until to) {
                val c = arena[i].toInt() and 0xFF
                if (c <= 0x20 || c >= 0x7F) return markMalformed(Rule.MALFORMED_FIELDS)
            }
            // RFC 9113 §8.3.1: an origin-form target, or `*` for an OPTIONS; a plain CONNECT has no path at all (checkRequestSet).
            val star = to - from == 1 && arena[from].toInt() == '*'.code
            val options = octetsAre(pseudoFrom[Pseudo.Method.ordinal], pseudoTo[Pseudo.Method.ordinal], "OPTIONS")
            if (to > from && arena[from].toInt() != '/'.code && !(star && options)) return markMalformed(Rule.MALFORMED_FIELDS)
        }
        if (FieldRules.checkName(arena, pseudoFrom[Pseudo.Method.ordinal], pseudoTo[Pseudo.Method.ordinal], NameCase.Any) !==
            FieldVerdict.Accepted
        ) {
            return markMalformed(Rule.MALFORMED_FIELDS)
        }
        if (extended && !isProtocolName(pseudoFrom[Pseudo.Protocol.ordinal], pseudoTo[Pseudo.Protocol.ordinal])) {
            markMalformed(Rule.MALFORMED_FIELDS)
        }
    }

    private fun octetsAre(
        from: Int,
        to: Int,
        text: String,
    ): Boolean {
        if (to - from != text.length) return false
        for (i in text.indices) if ((arena[from + i].toInt() and 0xFF) != text[i].code) return false
        return true
    }

    // RFC 8441 §4, RFC 9110 §7.8: `protocol-name ["/" protocol-version]`, each a token.
    private fun isProtocolName(
        from: Int,
        to: Int,
    ): Boolean {
        if (to == from) return false
        var slash = -1
        for (i in from until to) {
            val c = arena[i].toInt() and 0xFF
            if (c == '/'.code) {
                if (slash >= 0 || i == from || i == to - 1) return false
                slash = i
            } else if (!Syntax.isTchar(c)) {
                return false
            }
        }
        return true
    }

    // Reads a string literal at [at] into the arena: answers the offset after it, or a negative: -(rule ordinal + 1), or
    // STRING_NO_ROOM.
    private fun readString(
        block: ReadBuffer,
        at: Int,
        to: Int,
    ): Long {
        stringFrom = to
        stringTo = to
        if (at >= to) return -(Rule.HPACK_TRUNCATED + 1L)
        val huffman = block[at].toInt() and 0x80 != 0
        stringHuffman = if (huffman) Owed.Yes else Owed.No
        val r = PrefixedInteger.read(block, at, to, 7)
        if (r < 0) return -(Rule.HPACK_TRUNCATED + 1L)
        val start = at + PrefixedInteger.octets(r)
        val length = PrefixedInteger.value(r)
        stringFrom = start
        if (length > to - start) return -(Rule.HPACK_TRUNCATED + 1L)
        stringTo = start + length
        if (huffman) {
            val n = Huffman.decode(block, start, start + length, arena)
            if (n == Huffman.NO_ROOM) return STRING_NO_ROOM.toLong()
            if (n < 0) return -(Rule.HPACK_HUFFMAN + 1L)
        } else {
            if (arena.remaining() < length) return STRING_NO_ROOM.toLong()
            val p = arena.position()
            for (i in 0 until length) arena[p + i] = block[start + i]
            arena.position(p + length)
        }
        return (start + length).toLong()
    }

    private fun idOfIndex(index: Int): Int =
        if (index <=
            HpackStatic.SIZE
        ) {
            HpackStatic.nameIds[index]
        } else {
            table.id(index - HpackStatic.SIZE)
        }

    private fun copyName(index: Int): Boolean {
        if (index <= HpackStatic.SIZE) return copyText(HpackStatic.names[index])
        val d = index - HpackStatic.SIZE
        if (d > table.count) return false
        return copyStore(table.nameStart(d), table.nameEnd(d))
    }

    private fun copyValue(index: Int): Boolean {
        if (index <= HpackStatic.SIZE) return copyText(HpackStatic.values[index])
        val d = index - HpackStatic.SIZE
        return copyStore(table.valueStart(d), table.valueEnd(d))
    }

    private fun copyText(text: String): Boolean {
        if (arena.remaining() < text.length) return false
        val p = arena.position()
        for (i in text.indices) arena[p + i] = text[i].code.toByte()
        arena.position(p + text.length)
        return true
    }

    private fun copyStore(
        from: Int,
        to: Int,
    ): Boolean {
        if (arena.remaining() < to - from) return false
        val p = arena.position()
        val store = table.store
        for (i in from until to) arena[p + i - from] = store[i]
        arena.position(p + to - from)
        return true
    }

    // Checks one decoded field and adds a regular one to the section.
    private fun emit(
        ns: Int,
        ne: Int,
        vs: Int,
        ve: Int,
        kind: Int,
        regularSeen: Boolean,
        id: Int,
    ): Int {
        listSize += (ne - ns) + (ve - vs) + DynamicTable.ENTRY_OVERHEAD
        if (listSize > listLimit) return STEP_OVERRUN
        if (kind == RAW) {
            if (!fields.hasRoom()) return STEP_OVERRUN
            fields.add(id, ns, ne, vs, ve)
            return STEP_PSEUDO
        }
        if (ne > ns && arena[ns].toInt() == ':'.code) {
            val pseudo = PseudoRules.pseudoOf(arena, ns, ne)
            val shape =
                when (kind) {
                    RESPONSE -> MessageShape.Response
                    REQUEST -> MessageShape.Request
                    else -> MessageShape.Trailers
                }
            when (PseudoRules.admit(shape, pseudo, seen, regularSeen)) {
                PseudoVerdict.Accepted -> {
                    seen += pseudo
                    if (kind == REQUEST) {
                        pseudoFrom[pseudo.ordinal] = vs
                        pseudoTo[pseudo.ordinal] = ve
                        if (FieldRules.checkValue(arena, vs, ve) !== FieldVerdict.Accepted) markMalformed(Rule.MALFORMED_FIELDS)
                    } else {
                        status = parseStatus(vs, ve)
                    }
                }
                is PseudoVerdict.Duplicate -> markMalformed(if (kind == RESPONSE) Rule.MALFORMED_STATUS else Rule.MALFORMED_FIELDS)
                else -> markMalformed(Rule.MALFORMED_FIELDS)
            }
            return STEP_PSEUDO
        }
        if (FieldRules.checkName(arena, ns, ne, NameCase.Lower) !== FieldVerdict.Accepted ||
            FieldRules.checkValue(arena, vs, ve) !== FieldVerdict.Accepted ||
            FieldRules.checkConnectionSpecific(id, arena, vs, ve) !== FieldVerdict.Accepted
        ) {
            markMalformed(Rule.MALFORMED_FIELDS)
        }
        if (!fields.hasRoom()) return STEP_OVERRUN
        fields.add(id, ns, ne, vs, ve)
        return STEP_REGULAR
    }

    private fun markMalformed(rule: Int) {
        if (malformed == NO_RULE) malformed = rule
    }

    // Three digits, 100..599 and not 101 (RFC 9113 §8.3.2, §8.6); otherwise INVALID_STATUS.
    private fun parseStatus(
        vs: Int,
        ve: Int,
    ): Int =
        PseudoRules.statusCode(arena, vs, ve).fold(
            parsed = { if (it.code != 101) it.code else INVALID_STATUS },
            malformed = { INVALID_STATUS },
        )

    companion object {
        const val OK = -1
        const val OVERRUN = -2

        /** The section was over the list size or the field count, and was decoded to its end with its fields dropped (a server's). */
        const val TOO_LARGE = -3
        const val NO_RULE = -1

        /** How many times the list size a section that is only decoded for the table may have. */
        const val DROPPED_TIMES = 8L
        const val NO_STATUS = 0
        const val INVALID_STATUS = -1
        const val RESPONSE = 0
        const val TRAILERS = 1

        /** A request's field section (RFC 9113 §8.3.1): `:method`, `:scheme`, `:path` and `:authority` are read, [hasPseudo] tells which. */
        const val REQUEST = 3
        private val PSEUDOS = Pseudo.entries.size
        private val CONTENT_LENGTH = FieldNames.idOf(FieldNames.ContentLength)

        /** Every field as decoded, pseudo-fields included, unchecked: for the HPACK vectors. */
        const val RAW = 2
        private const val STRING_NO_ROOM = Int.MIN_VALUE
        private const val STEP_PSEUDO = 0
        private const val STEP_REGULAR = 1
        private const val STEP_OVERRUN = 2
    }
}

/**
 * Encodes HPACK field sections (RFC 7541) into a buffer it owns, with a dynamic table bounded by the peer's
 * SETTINGS_HEADER_TABLE_SIZE. Indexes repeated fields (Authorization and Proxy-Authorization never: RFC 7541 §7.1.3),
 * Huffman-codes a string only when that is shorter. One per connection; allocation-free once its buffer has grown to
 * the largest block.
 */
internal class HpackEncoder(
    tableCapacity: Int,
    private val factory: BufferFactory,
    /** What a recording of the connection is told of each block. */
    val blocks: BlocksWritten = BlocksWritten.Off,
) {
    private val table = DynamicTable(tableCapacity, factory)

    /** The connection ended: the table's and the block's memory goes back to the factory it came from. */
    fun release() {
        table.release()
        block.freeNativeMemory()
        if (blocks is BlocksWritten.On) blocks.release()
    }

    private var pendingUpdate = NO_UPDATE
    private var smallestUpdate = NO_UPDATE

    /** The encoded block, position 0 to its end. */
    var block: PlatformBuffer = factory.allocate(1024.bytes)
        private set

    /** The peer's SETTINGS_HEADER_TABLE_SIZE arrived: the table this side uses is that, at most its own capacity. */
    fun peerTableSize(size: Long) {
        val use = minOf(size, table.capacity.toLong()).toInt()
        if (use == table.maxSize && pendingUpdate == NO_UPDATE) return
        if (smallestUpdate == NO_UPDATE || use < smallestUpdate) smallestUpdate = use
        pendingUpdate = use
        table.resize(use)
    }

    fun begin() {
        block.position(0)
        block.setLimit(block.capacity)
        if (blocks is BlocksWritten.On) blocks.begin()
        // RFC 7541 §4.2: the smallest size since the last block, then the final one, when they differ.
        if (pendingUpdate != NO_UPDATE) {
            if (smallestUpdate < pendingUpdate) writeInt(smallestUpdate, 5, 0x20)
            writeInt(pendingUpdate, 5, 0x20)
            pendingUpdate = NO_UPDATE
            smallestUpdate = NO_UPDATE
        }
    }

    /** Ends the block: [block] reads from 0 to its end. */
    fun end() {
        block.setLimit(block.position())
        block.position(0)
    }

    /** A pseudo-field from the static table's [nameIndex] with [value]: indexed when [exactIndex] matches. */
    fun pseudo(
        nameIndex: Int,
        exactIndex: Int,
        value: String,
        indexing: Boolean,
    ) {
        if (exactIndex > 0) {
            writeInt(exactIndex, 7, 0x80)
            return
        }
        val dynamic = findText(HpackStatic.names[nameIndex], value)
        if (dynamic > 0) {
            writeInt(HpackStatic.SIZE + dynamic, 7, 0x80)
            return
        }
        if (indexing) writeInt(nameIndex, 6, 0x40) else writeInt(nameIndex, 4, 0x00)
        writeText(value)
        if (indexing) addText(HpackStatic.names[nameIndex], value)
    }

    /** A pseudo-field the static table has no name for (RFC 8441's `:protocol`): a literal with a new name, never indexed. */
    fun pseudoNamed(
        name: String,
        value: String,
    ) {
        writeInt(0, 4, 0x00)
        writeLowerName(name)
        writeText(value)
    }

    /** The pseudo-field of the static table's [nameIndex] with the value of field [index] of [fields] (`:authority`). */
    fun pseudoValue(
        nameIndex: Int,
        fields: Fields,
        index: Int,
    ) {
        fields.valueBytes(index) { b, from, to -> pseudoBytes(nameIndex, b, from, to) }
    }

    private fun pseudoBytes(
        nameIndex: Int,
        value: ReadBuffer,
        from: Int,
        to: Int,
    ) {
        val name = HpackStatic.names[nameIndex]
        val exact = findBytes(name, value, from, to)
        if (exact > 0) {
            writeInt(HpackStatic.SIZE + exact, 7, 0x80)
            return
        }
        writeInt(nameIndex, 6, 0x40)
        writeBytes(value, from, to)
        addField(name, value, from, to)
    }

    /** Field [index] of [fields], its name in lower case. */
    fun field(
        fields: Fields,
        index: Int,
    ) {
        val name = fields.name(index).text
        val id = FieldNames.idOf(fields.name(index))
        fields.valueBytes(index) { b, from, to -> fieldBytes(name, id, b, from, to) }
    }

    private fun fieldBytes(
        name: String,
        id: Int,
        value: ReadBuffer,
        from: Int,
        to: Int,
    ) {
        val sensitive = id == AUTHORIZATION || id == PROXY_AUTHORIZATION
        if (!sensitive) {
            val exact = findBytes(name, value, from, to)
            if (exact > 0) {
                writeInt(HpackStatic.SIZE + exact, 7, 0x80)
                return
            }
        }
        val staticName = HpackStatic.indexOfName(id)
        val nameIndex = if (staticName > 0) staticName else findName(name).let { if (it > 0) HpackStatic.SIZE + it else 0 }
        val indexing = !sensitive && name.length + (to - from) + DynamicTable.ENTRY_OVERHEAD <= table.maxSize / 2
        when {
            sensitive -> writeInt(nameIndex, 4, 0x10)
            indexing -> writeInt(nameIndex, 6, 0x40)
            else -> writeInt(nameIndex, 4, 0x00)
        }
        if (nameIndex == 0) writeLowerName(name)
        val octets = writeBytes(value, from, to)
        if (blocks is BlocksWritten.On && blocks.hiding.hides(name)) {
            val end = block.position()
            blocks.secret(end - octets, end, value, from, to, if (octets < to - from) Owed.Yes else Owed.No)
        }
        if (indexing) addField(name, value, from, to)
    }

    // ── the dynamic table ────────────────────────────────────────────────────────────────────────────────────────────

    private fun findText(
        name: String,
        value: String,
    ): Int {
        val store = table.store
        for (d in 1..table.count) {
            if (!sameText(store, table.nameStart(d), table.nameEnd(d), name)) continue
            if (sameText(store, table.valueStart(d), table.valueEnd(d), value)) return d
        }
        return 0
    }

    private fun findBytes(
        name: String,
        value: ReadBuffer,
        from: Int,
        to: Int,
    ): Int {
        val store = table.store
        for (d in 1..table.count) {
            if (!sameName(store, table.nameStart(d), table.nameEnd(d), name)) continue
            val vs = table.valueStart(d)
            if (table.valueEnd(d) - vs != to - from) continue
            var same = true
            for (i in 0 until to - from) {
                if (store[vs + i] != value[from + i]) {
                    same = false
                    break
                }
            }
            if (same) return d
        }
        return 0
    }

    private fun findName(name: String): Int {
        val store = table.store
        for (d in 1..table.count) if (sameName(store, table.nameStart(d), table.nameEnd(d), name)) return d
        return 0
    }

    private fun sameText(
        store: ReadBuffer,
        from: Int,
        to: Int,
        text: String,
    ): Boolean {
        if (to - from != text.length) return false
        for (i in text.indices) if (store[from + i].toInt() != text[i].code) return false
        return true
    }

    private fun sameName(
        store: ReadBuffer,
        from: Int,
        to: Int,
        name: String,
    ): Boolean {
        if (to - from != name.length) return false
        for (i in name.indices) if (store[from + i].toInt() != Syntax.lower(name[i].code)) return false
        return true
    }

    // Adds a text entry: its octets are staged after the block's end, then copied into the table.
    private fun addText(
        name: String,
        value: String,
    ) {
        ensure(name.length + value.length)
        val at = block.position()
        for (i in name.indices) block[at + i] = name[i].code.toByte()
        for (i in value.indices) block[at + name.length + i] = value[i].code.toByte()
        table.add(block, at, at + name.length, at + name.length, at + name.length + value.length, -1)
    }

    private fun addField(
        name: String,
        value: ReadBuffer,
        from: Int,
        to: Int,
    ) {
        val length = to - from
        ensure(name.length + length)
        val at = block.position()
        for (i in name.indices) block[at + i] = Syntax.lower(name[i].code).toByte()
        for (i in 0 until length) block[at + name.length + i] = value[from + i]
        table.add(block, at, at + name.length, at + name.length, at + name.length + length, -1)
    }

    // ── writing ──────────────────────────────────────────────────────────────────────────────────────────────────────

    private fun writeInt(
        value: Int,
        prefix: Int,
        flags: Int,
    ) {
        ensure(6)
        PrefixedInteger.write(value, prefix, flags, block)
    }

    private fun writeText(text: String) {
        val huffman = Huffman.encodedLength(text)
        if (huffman < text.length) {
            writeInt(huffman, 7, 0x80)
            ensure(huffman)
            Huffman.encode(text, block)
        } else {
            writeInt(text.length, 7, 0)
            ensure(text.length)
            for (c in text) block.writeByte(c.code.toByte())
        }
    }

    private fun writeLowerName(name: String) {
        var lower = true
        for (c in name) if (c in 'A'..'Z') lower = false
        // A name with upper case (RFC 9113 §8.2.1 wants lower) goes raw, lowered as written: no string is made.
        if (lower) {
            writeText(name)
            return
        }
        writeInt(name.length, 7, 0)
        ensure(name.length)
        for (c in name) block.writeByte(Syntax.lower(c.code).toByte())
    }

    // Answers how many octets the string takes after its length: fewer than its value when it is in Huffman code.
    private fun writeBytes(
        value: ReadBuffer,
        from: Int,
        to: Int,
    ): Int {
        val length = to - from
        val huffman = Huffman.encodedLength(value, from, to)
        if (huffman < length) {
            writeInt(huffman, 7, 0x80)
            ensure(huffman)
            Huffman.encode(value, from, to, block)
        } else {
            writeInt(length, 7, 0)
            ensure(length)
            val p = block.position()
            for (i in 0 until length) block[p + i] = value[from + i]
            block.position(p + length)
        }
        return minOf(huffman, length)
    }

    private fun ensure(bytes: Int) {
        if (block.remaining() >= bytes) return
        val used = block.position()
        val grown = factory.allocate((maxOf(block.capacity * 2, used + bytes + 64)).bytes)
        for (i in 0 until used) grown[i] = block[i]
        grown.position(used)
        // The block it replaces goes back to the factory: nothing reads it again (the table keeps its own octets).
        val old = block
        block = grown
        old.freeNativeMemory()
    }

    private companion object {
        const val NO_UPDATE = -1
        val AUTHORIZATION = FieldNames.idOf(FieldNames.Authorization)
        val PROXY_AUTHORIZATION = FieldNames.idOf(FieldNames.ProxyAuthorization)
    }
}
