package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readString
import com.ditchoom.http.HeadLimits
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A value read from the dynamic table must not be a view of it: a later entry of the same block may evict that entry and
 * be written over its bytes (RFC 7541 §4.4). The decoder copies it out as it reads it.
 */
class HpackLifetimeTest {
    private fun indexedLiteral(
        name: String,
        value: String,
    ): ByteArray = bytes(0x40, name.length) + ascii(name) + bytes(value.length) + ascii(value)

    @Test
    fun aTableValueEvictedAndOverwrittenLaterInTheSameBlockStaysAsItWasRead() {
        // A 64-octet table: each 61-octet entry evicts the one before, which empties the table, so it is written at the
        // start of the store, over the bytes the first entry had.
        val decoder = HpackDecoder(64, HeadLimits.Default, BufferFactory.managed())
        decoder.sizeLimit = 64
        val filler = "f".repeat(26)
        var block = bytes(0x20 or 0x1F, 64 - 31) + indexedLiteral("x-a", "v1") + bytes(0x80 or 62)
        for (k in 0 until 5) block += indexedLiteral("x-${'b' + k}", filler)
        assertEquals(HpackDecoder.OK, decoder.decode(buffer(block), 0, block.size, HpackDecoder.RAW))
        val f = decoder.fields
        val values = List(f.size) { i -> f.name(i).text + "=" + f.value(i).let { v -> v.readString(v.remaining()) } }
        assertEquals("x-a=v1", values[0])
        assertEquals("x-a=v1", values[1], "the indexed field read before its entry was evicted and overwritten")
        assertEquals("x-f=$filler", values[6])
        assertEquals(1, decoder.table.count)
    }
}
