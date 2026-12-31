package com.ditchoom.websocket.conformance

import com.ditchoom.websocket.conformance.Ev.Msg

/*
 * Autobahn|Testsuite section 9 (limits and performance): messages of 64 KiB to 16 MiB, whole, in fragments, and in small
 * writes (9.1-9.6), and 1000 round trips of small messages (9.7, 9.8). The sizes, payloads, fragment sizes and chop sizes
 * are the testsuite's own (`case9_*.py`).
 *
 * A big message is never held as a row's steps or events: its bytes are cut from one shared pattern generated once, the
 * script's steps are views of that pattern made on demand, and the echo is judged by its length and a 64 bit FNV-1a hash
 * of every byte (the testsuite itself checks only the length), so a 16 MiB case costs the carrier's own work and no more.
 */

private const val KIB = 1024
private const val MIB = 1024 * 1024

/** [unit] repeated to [size] bytes, as `sendFrame(payload = unit, payload_len = size)` does. */
private fun repeated(
    unit: ByteArray,
    size: Int,
): ByteArray = ByteArray(size) { unit[it % unit.size] }

private val textPattern: ByteArray by lazy { repeated("BAsd7&jh23".encodeToByteArray(), 16 * MIB) }
private val binaryPattern: ByteArray by lazy { repeated(byteArrayOf(0x00, 0xFE.toByte(), 0x23, 0xFA.toByte(), 0xF0.toByte()), 16 * MIB) }
private val starPattern: ByteArray by lazy { repeated(byteArrayOf('*'.code.toByte()), 4 * MIB) }
private val fePattern: ByteArray by lazy { repeated(byteArrayOf(0xFE.toByte()), 4 * MIB) }

/** The hash of the first [length] bytes of [bytes]; lengths asked for in rising order cost one pass between them. */
private class PrefixHashes(
    private val bytes: ByteArray,
) {
    private var at = 0
    private var hash = DIGEST_BASIS

    fun of(length: Int): Long {
        check(length >= at) { "hashes are asked for in rising order" }
        var h = hash
        for (k in at until length) h = (h xor (bytes[k].toLong() and 0xFF)) * DIGEST_PRIME
        at = length
        hash = h
        return h
    }
}

private val echoedAndClosed = CloseExpect.Required(true, listOf(1000), true)

private fun bulkRow(
    id: String,
    what: String,
    bulk: Bulk,
    hashes: PrefixHashes,
) = AutobahnRow(
    AutobahnId.of(id),
    what,
    emptyList(),
    Tail.Drop,
    true,
    Expect(listOf(Ev.Digest(bulk.binary, bulk.length.toLong(), hashes.of(bulk.length))), emptyList(), echoedAndClosed),
    bulk,
)

private fun size(n: Int): String =
    if (n >= MIB) {
        "${n / MIB}M"
    } else if (n >= KIB) {
        "${n / KIB}k"
    } else {
        "$n"
    }

/** The 54 cases of section 9, in the testsuite's order. */
internal val autobahnRows9: List<AutobahnRow> by lazy {
    buildList {
        val sizes = listOf(64 * KIB, 256 * KIB, MIB, 4 * MIB, 8 * MIB, 16 * MIB)
        for ((group, binary) in listOf(1 to false, 2 to true)) {
            val pattern = if (binary) binaryPattern else textPattern
            val hashes = PrefixHashes(pattern)
            sizes.forEachIndexed { i, n ->
                val kind = if (binary) "binary" else "text"
                add(bulkRow("9.$group.${i + 1}", "Send $kind message of ${size(n)}.", Bulk(binary, pattern, n, null, null), hashes))
            }
        }
        val fragments = listOf(64, 256, KIB, 4 * KIB, 16 * KIB, 64 * KIB, 256 * KIB, MIB, 4 * MIB)
        for ((group, binary) in listOf(3 to false, 4 to true)) {
            val pattern = if (binary) fePattern else starPattern
            val hashes = PrefixHashes(pattern)
            fragments.forEachIndexed { i, f ->
                val kind = if (binary) "binary" else "text"
                val what = "Send fragmented $kind message of 4M in fragments of ${size(f)}."
                add(bulkRow("9.$group.${i + 1}", what, Bulk(binary, pattern, 4 * MIB, f, null), hashes))
            }
        }
        val chops = listOf(64, 128, 256, 512, 1024, 2048)
        for ((group, binary) in listOf(5 to false, 6 to true)) {
            val pattern = if (binary) binaryPattern else textPattern
            val hashes = PrefixHashes(pattern)
            chops.forEachIndexed { i, c ->
                val kind = if (binary) "binary" else "text"
                add(
                    bulkRow(
                        "9.$group.${i + 1}",
                        "Send $kind message of 1M in writes of $c octets.",
                        Bulk(binary, pattern, MIB, null, c),
                        hashes,
                    ),
                )
            }
        }
        // 9.7 text and 9.8 binary: 1000 messages of 0, 16, 64, 256, 1024 and 4096 octets, each sent when the last was echoed
        for ((group, binary) in listOf(7 to false, 8 to true)) {
            listOf(0, 16, 64, 256, 1024, 4096).forEachIndexed { i, n ->
                val payload = Bytes(ByteArray(n) { (if (binary) 0xFE else '*'.code).toByte() })
                val steps = ArrayList<Step>()
                repeat(1000) {
                    if (it > 0) steps += Step.Pause(null)
                    steps += Step.Frame(if (binary) 2 else 1, payload)
                }
                val echoes = List(1000) { Msg(binary, payload) }
                add(
                    AutobahnRow(
                        AutobahnId.of("9.$group.${i + 1}"),
                        "1000 ${if (binary) "binary" else "text"} messages of $n octets, each after the last echo.",
                        steps,
                        Tail.Drop,
                        true,
                        Expect(echoes, emptyList(), echoedAndClosed),
                    ),
                )
            }
        }
    }.sortedBy { it.id }
}
