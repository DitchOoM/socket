package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readString
import com.ditchoom.http.FieldList
import com.ditchoom.http.HeadLimits
import com.ditchoom.sansio.FieldName
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The public HPACK vectors (github.com/http2jp/hpack-test-case, MIT, vendored under resources/hpack-test-case): eight
 * encoders' stories, 32 each, every case decoded in order on one context and compared field by field. Then every
 * story's regular fields are encoded by [HpackEncoder] and decoded back, on one context per story.
 */
class HpackVectorTest {
    class Case(
        val tableSize: Int,
        val wire: ByteArray,
        val headers: List<Pair<String, String>>,
    )

    @Test
    fun everyStoryOfEveryEncoderDecodes() {
        var cases = 0
        val stories = stories()
        assertTrue(stories.size >= 250, "eight encoders' stories: ${stories.size}")
        for ((name, story) in stories) {
            val decoder = HpackDecoder(1 shl 16, big, BufferFactory.managed())
            for ((i, c) in story.withIndex()) {
                decoder.sizeLimit = c.tableSize
                val r = decoder.decode(buffer(c.wire), 0, c.wire.size, HpackDecoder.RAW)
                assertEquals(HpackDecoder.OK, r, "$name case $i: decode answered $r")
                assertEquals(c.headers, fieldsOf(decoder), "$name case $i")
                cases++
            }
        }
        assertTrue(cases > 10_000, "$cases cases")
    }

    @Test
    fun everyStoryRoundTripsThroughTheEncoder() {
        for ((name, story) in stories().filter { it.first.startsWith("raw") || it.first.startsWith("nghttp2/") }) {
            val encoder = HpackEncoder(4096, BufferFactory.managed())
            val decoder = HpackDecoder(4096, big, BufferFactory.managed())
            for ((i, c) in story.withIndex()) {
                // FieldList refuses what a sender may not add (RFC 9110 §5.5): those vectors are left out.
                val regular = c.headers.filter { (n, v) -> !n.startsWith(":") && v.trim() == v && v.none { it.code < 0x20 && it != '\t' } }
                val list = FieldList(BufferFactory.managed())
                for ((n, v) in regular) list.addBinary(FieldName(n), buffer(v.encodeToByteArray()))
                encoder.begin()
                for (k in 0 until list.size) encoder.field(list, k)
                encoder.end()
                val block = encoder.block
                val r = decoder.decode(block, 0, block.remaining(), HpackDecoder.RAW)
                assertEquals(HpackDecoder.OK, r, "$name case $i")
                assertEquals(regular, fieldsOf(decoder), "$name case $i round trip")
            }
        }
    }

    private val big = HeadLimits.Default.withMaxHeadBytes((1 shl 20).bytes).withMaxFields(4096)

    private fun fieldsOf(decoder: HpackDecoder): List<Pair<String, String>> {
        val f = decoder.fields
        return List(f.size) { i ->
            val v = f.value(i)
            f.name(i).text to v.readString(v.remaining())
        }
    }

    companion object {
        /** Every story in the vendored zip, by its path, in story order. */
        fun stories(): List<Pair<String, List<Case>>> {
            val zip = HpackVectorTest::class.java.getResourceAsStream("/hpack-test-case/stories.zip") ?: error("vectors missing")
            val out = ArrayList<Pair<String, List<Case>>>()
            ZipInputStream(zip).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    if (!e.name.endsWith(".json")) continue
                    out.add(e.name to parseStory(z.readBytes().decodeToString()))
                }
            }
            return out.sortedBy { it.first }
        }

        private fun parseStory(text: String): List<Case> {
            @Suppress("UNCHECKED_CAST")
            val root = Json(text).value() as Map<String, Any?>

            @Suppress("UNCHECKED_CAST")
            val cases = root["cases"] as List<Map<String, Any?>>
            var size = 4096
            return cases.map { c ->
                (c["header_table_size"] as? Long)?.let { size = it.toInt() }
                val hex = c["wire"] as String
                val wire = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

                @Suppress("UNCHECKED_CAST")
                val headers = (c["headers"] as List<Map<String, String>>).map { it.entries.single().let { e -> e.key to e.value } }
                Case(size, wire, headers)
            }
        }
    }

    /** Just enough JSON for the vectors. */
    private class Json(
        private val s: String,
    ) {
        private var i = 0

        fun value(): Any? {
            skip()
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> also(4, true)
                'f' -> also(5, false)
                'n' -> also(4, null)
                else -> num()
            }
        }

        private fun also(
            n: Int,
            v: Any?,
        ): Any? {
            i += n
            return v
        }

        private fun skip() {
            while (s[i].isWhitespace()) i++
        }

        private fun obj(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++
            skip()
            if (s[i] == '}') return m.also { i++ }
            while (true) {
                skip()
                val k = str()
                skip()
                i++ // :
                m[k] = value()
                skip()
                if (s[i++] == '}') return m
            }
        }

        private fun arr(): List<Any?> {
            val l = ArrayList<Any?>()
            i++
            skip()
            if (s[i] == ']') return l.also { i++ }
            while (true) {
                l.add(value())
                skip()
                if (s[i++] == ']') return l
            }
        }

        private fun num(): Long {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] == '-')) i++
            return s.substring(start, i).toLong()
        }

        private fun str(): String {
            i++
            val b = StringBuilder()
            while (true) {
                val c = s[i++]
                when (c) {
                    '"' -> return b.toString()
                    '\\' -> {
                        when (val e = s[i++]) {
                            'n' -> b.append('\n')
                            't' -> b.append('\t')
                            'r' -> b.append('\r')
                            'b' -> b.append('\b')
                            'f' -> b.append('\u000c')
                            'u' -> {
                                b.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> b.append(e)
                        }
                    }
                    else -> b.append(c)
                }
            }
        }
    }
}
