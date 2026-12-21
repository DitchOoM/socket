// Third-party notice: THIRD_PARTY_NOTICES/ietf-rfc.md
// Copied by hand from the IETF RFC code components named here: RFC 7541 (HPACK) Appendix C, the worked examples C.2 to C.6 (request and response header blocks, with and without Huffman coding).
// Code components of an RFC are under the Revised BSD licence (IETF Trust Legal Provisions s.4); the RFC text around them is not copied.
package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.http.HeadLimits
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Split
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script

/** How a story of header blocks ended on one decoder context. */
internal sealed interface HpackVerdict {
    /** Every one of [blocks] blocks decoded to exactly its expected fields (and, where the row pins it, its table size). */
    data class Decoded(
        val blocks: Int,
    ) : HpackVerdict

    /** Block [block] decoded, to [observed] instead of [expected] (name: value, in order). */
    data class FieldsDiffer(
        val block: Int,
        val expected: List<String>,
        val observed: List<String>,
    ) : HpackVerdict

    /** Block [block] left the dynamic table at [observed] octets, not [expected] (RFC 7541 section 4.1). */
    data class TableDiffers(
        val block: Int,
        val expected: Int,
        val observed: Int,
    ) : HpackVerdict

    /** The decoder refused block [block] with its answer [code]. */
    data class Refused(
        val block: Int,
        val code: Int,
    ) : HpackVerdict
}

/** What a story's blocks must decode to: per block the fields, and for an RFC example the dynamic table's size after it. */
private class Story(
    val capacity: Int,
    val tableSizes: List<Int>,
    val wire: List<ByteArray>,
    val fields: List<List<String>>,
    val tableAfter: List<Int>?,
)

private fun hexBytes(hex: String): ByteArray {
    val clean = hex.replace(" ", "")
    return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

private fun fieldList(vararg fields: Pair<String, String>): List<String> = fields.map { (n, v) -> "$n: $v" }

private fun vectorStory(v: HpackStoryVector): Story {
    val lines = v.blocks.split('\n')
    val expected = hpackFieldsOf(v.story).split('\u000c')
    check(lines.size == expected.size) { "${v.encoder} story ${v.story}: ${lines.size} blocks, ${expected.size} expected field lists" }
    return Story(
        capacity = 1 shl 16,
        tableSizes = lines.map { it.substringBefore('\t').toInt() },
        wire = lines.map { hexBytes(it.substringAfter('\t')) },
        fields = expected.map { block -> if (block.isEmpty()) emptyList() else block.split('\n').map { it.replace("\t", ": ") } },
        tableAfter = null,
    )
}

private class Example(
    val id: CaseId,
    val story: Story,
)

private fun example(
    section: String,
    rule: String,
    capacity: Int,
    vararg blocks: Triple<String, List<String>, Int>,
) = Example(
    CaseId.Rfc(7541, section, rule),
    Story(capacity, blocks.map { capacity }, blocks.map { hexBytes(it.first) }, blocks.map { it.second }, blocks.map { it.third }),
)

private val requestFirst = fieldList(":method" to "GET", ":scheme" to "http", ":path" to "/", ":authority" to "www.example.com")
private val requestSecond = requestFirst + fieldList("cache-control" to "no-cache")
private val requestThird =
    fieldList(
        ":method" to "GET",
        ":scheme" to "https",
        ":path" to "/index.html",
        ":authority" to "www.example.com",
        "custom-key" to "custom-value",
    )
private val date1 = "Mon, 21 Oct 2013 20:13:21 GMT"
private val location = "https://www.example.com"
private val responseFirst =
    fieldList(":status" to "302", "cache-control" to "private", "date" to date1, "location" to location)
private val responseSecond =
    fieldList(":status" to "307", "cache-control" to "private", "date" to date1, "location" to location)
private val responseThird =
    fieldList(
        ":status" to "200",
        "cache-control" to "private",
        "date" to "Mon, 21 Oct 2013 20:13:22 GMT",
        "location" to location,
        "content-encoding" to "gzip",
        "set-cookie" to "foo=ASDJKHQKBZXOQWEOPIUAXQWEOIU; max-age=3600; version=1",
    )

/** RFC 7541 Appendix C, example by example: C.2 single representations, C.3 / C.4 requests, C.5 / C.6 responses. */
private val appendixC: List<Example> =
    listOf(
        example(
            "C.2.1",
            "literal with indexing, new name",
            4096,
            Triple("400a 6375 7374 6f6d 2d6b 6579 0d63 7573 746f 6d2d 6865 6164 6572", fieldList("custom-key" to "custom-header"), 55),
        ),
        example(
            "C.2.2",
            "literal without indexing, indexed name",
            4096,
            Triple("040c 2f73 616d 706c 652f 7061 7468", fieldList(":path" to "/sample/path"), 0),
        ),
        example(
            "C.2.3",
            "literal never indexed",
            4096,
            Triple("1008 7061 7373 776f 7264 0673 6563 7265 74", fieldList("password" to "secret"), 0),
        ),
        example("C.2.4", "indexed field", 4096, Triple("82", fieldList(":method" to "GET"), 0)),
        example(
            "C.3",
            "requests without Huffman",
            4096,
            Triple("8286 8441 0f77 7777 2e65 7861 6d70 6c65 2e63 6f6d", requestFirst, 57),
            Triple("8286 84be 5808 6e6f 2d63 6163 6865", requestSecond, 110),
            Triple("8287 85bf 400a 6375 7374 6f6d 2d6b 6579 0c63 7573 746f 6d2d 7661 6c75 65", requestThird, 164),
        ),
        example(
            "C.4",
            "requests with Huffman",
            4096,
            Triple("8286 8441 8cf1 e3c2 e5f2 3a6b a0ab 90f4 ff", requestFirst, 57),
            Triple("8286 84be 5886 a8eb 1064 9cbf", requestSecond, 110),
            Triple("8287 85bf 4088 25a8 49e9 5ba9 7d7f 8925 a849 e95b b8e8 b4bf", requestThird, 164),
        ),
        example(
            "C.5",
            "responses without Huffman, table of 256",
            256,
            Triple(
                "4803 3330 3258 0770 7269 7661 7465 611d 4d6f 6e2c 2032 3120 4f63 7420 3230 3133 2032 303a 3133 3a32 3120 474d 54" +
                    "6e17 6874 7470 733a 2f2f 7777 772e 6578 616d 706c 652e 636f 6d",
                responseFirst,
                222,
            ),
            Triple("4803 3330 37c1 c0bf", responseSecond, 222),
            Triple(
                "88c1 611d 4d6f 6e2c 2032 3120 4f63 7420 3230 3133 2032 303a 3133 3a32 3220 474d 54c0 5a04 677a 6970 7738 666f 6f3d " +
                    "4153 444a 4b48 514b 425a 584f 5157 454f 5049 5541 5851 5745 4f49 553b 206d 6178 2d61 6765 3d33 3630 303b 2076 " +
                    "6572 7369 6f6e 3d31",
                responseThird,
                215,
            ),
        ),
        example(
            "C.6",
            "responses with Huffman, table of 256",
            256,
            Triple(
                "4882 6402 5885 aec3 771a 4b61 96d0 7abe 9410 54d4 44a8 2005 9504 0b81 66e0 82a6 2d1b ff6e 919d 29ad 1718 63c7 " +
                    "8f0b 97c8 e9ae 82ae 43d3",
                responseFirst,
                222,
            ),
            Triple("4883 640e ffc1 c0bf", responseSecond, 222),
            Triple(
                "88c1 6196 d07a be94 1054 d444 a820 0595 040b 8166 e084 a62d 1bff c05a 839b d9ab 77ad 94e7 821d d7f2 e6c7 b335 " +
                    "dfdf cd5b 3960 d5af 2708 7f36 72c1 ab27 0fb5 291f 9587 3160 65c0 03ed 4ee5 b106 3d50 07",
                responseThird,
                215,
            ),
        ),
    )

/**
 * The HPACK decoder (RFC 7541) against two sets of header blocks, one decoder context per story (a story is a sequence of
 * blocks whose dynamic table carries from one to the next, so the story is the unit):
 *
 *  - RFC 7541 Appendix C, the specification's own examples, with the dynamic table's size after each block;
 *  - stories of three encoders of http2jp/hpack-test-case ([HpackStoryVector], generated by
 *    scripts/conformance/hpack_vectors.py): python-hpack (Huffman everywhere, every field indexed, so the table churns and
 *    evicts), nghttp2-change-table-size (Huffman on and off, table size updates that shrink it) and go-hpack (Huffman, nothing
 *    indexed). The full eight encoders stay in the JVM-only [HpackVectorTest], which reads the corpus's zip.
 *
 * A header block reaches the decoder whole (the frame layer joins CONTINUATION before it), so a row runs at the whole split
 * only: cutting a block has no machine to see it ([splitsOf]).
 */
internal class HpackConformanceTest : ConformanceTable<HpackVerdict>("hpack") {
    override val workBudget get() = WorkBudget(base = 16, perByte = 3)

    private val stories: Map<CaseId, Story> =
        buildMap {
            for (v in hpackStoryVectors) put(CaseId.HpackStory(v.encoder, v.story), vectorStory(v))
            for (e in appendixC) put(e.id, e.story)
        }

    override val cases: List<Case<HpackVerdict>> =
        stories.map { (id, story) ->
            Case(id, script { for (block in story.wire) peer(buffer(block)) }, HpackVerdict.Decoded(story.wire.size))
        }

    override fun splitsOf(case: Case<HpackVerdict>): List<Split> = listOf(Split.Whole)

    private val big = HeadLimits.Default.withMaxHeadBytes((1 shl 20).bytes).withMaxFields(4096)

    override fun observe(
        case: Case<HpackVerdict>,
        steps: List<Step>,
    ): HpackVerdict {
        val story = stories.getValue(case.id)
        val blocks = steps.filterIsInstance<Step.Peer>()
        check(blocks.size == story.wire.size) { "${case.id.source}: ${blocks.size} steps for ${story.wire.size} blocks" }
        val decoder = HpackDecoder(story.capacity, big, BufferFactory.managed())
        for ((i, step) in blocks.withIndex()) {
            decoder.sizeLimit = story.tableSizes[i]
            val r = decoder.decode(step.bytes, step.bytes.position(), step.bytes.limit(), HpackDecoder.RAW)
            if (r != HpackDecoder.OK) return HpackVerdict.Refused(i, r)
            val f = decoder.fields
            val observed =
                List(f.size) { k ->
                    val v = f.value(k)
                    f.name(k).text + ": " + v.readText(v.remaining())
                }
            if (observed != story.fields[i]) return HpackVerdict.FieldsDiffer(i, story.fields[i], observed)
            val tableAfter = story.tableAfter?.get(i)
            if (tableAfter != null && decoder.table.size != tableAfter) return HpackVerdict.TableDiffers(i, tableAfter, decoder.table.size)
        }
        return HpackVerdict.Decoded(blocks.size)
    }
}
