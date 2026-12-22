package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.Method
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The peer's HPACK encoder against our decoder, over a client connection, whatever the table size we advertise (RFC 9113 §6.5.3,
 * RFC 7541 §4.2): until our SETTINGS is acknowledged the peer may use the default 4096, after it only the setting. A reference table
 * in the test follows the same rules; a block with an index, a size or a size update the rule refuses must end the connection with
 * COMPRESSION_ERROR, any other must decode to exactly what the reference says, and no input may reach past the table's memory.
 */
class HpackTableSizeTest {
    private class Model(
        val setting: Int,
    ) {
        var limit = maxOf(setting, 4096)
        var max = 4096
        val table = ArrayList<Pair<String, String>>() // newest first
        var size = 0

        fun acknowledged() {
            limit = setting
        }

        fun insert(
            name: String,
            value: String,
        ) {
            val entry = name.length + value.length + 32
            if (entry > max) {
                table.clear()
                size = 0
                return
            }
            while (size + entry > max) evict()
            table.add(0, name to value)
            size += entry
        }

        fun resize(to: Int) {
            max = to
            while (size > max) evict()
        }

        private fun evict() {
            val last = table.removeAt(table.size - 1)
            size -= last.first.length + last.second.length + 32
        }
    }

    private fun int(
        prefix: Int,
        flags: Int,
        value: Int,
    ): ByteArray {
        val top = (1 shl prefix) - 1
        if (value < top) return bytes(flags or value)
        var out = bytes(flags or top)
        var rest = value - top
        while (rest >= 128) {
            out += bytes((rest and 0x7F) or 0x80)
            rest = rest ushr 7
        }
        return out + bytes(rest)
    }

    private fun string(text: String): ByteArray = int(7, 0, text.length) + ascii(text)

    private class Block(
        val bytes: ByteArray,
        val fields: List<Pair<String, String>>,
        val broken: Boolean,
        val trace: String = "",
    )

    private fun word(
        random: Random,
        length: Int,
        alphabet: String,
    ): String = CharArray(length) { alphabet[random.nextInt(alphabet.length)] }.concatToString()

    private fun block(
        random: Random,
        model: Model,
    ): Block {
        var out = ByteArray(0)
        val fields = ArrayList<Pair<String, String>>()
        var first = true
        var status = false
        val trace = StringBuilder("limit=${model.limit} max=${model.max} count=${model.table.size} size=${model.size}:")
        val ops = random.nextInt(1, 7)
        for (k in 0 until ops) {
            val value =
                when (random.nextInt(12)) {
                    0 -> word(random, random.nextInt(2000, 4200), "abcdefghij")
                    in 1..3 -> word(random, random.nextInt(0, 300), "abcdefghijklmnop0123")
                    else -> word(random, random.nextInt(0, 24), "abcdefgh01")
                }
            val name = "x-" + word(random, random.nextInt(1, 18), "abcdefgh-")
            val dynamic = model.table.size
            var kind = random.nextInt(8)
            if (dynamic == 0 && (kind == 3 || kind >= 6) && random.nextInt(10) != 0) kind = 1
            trace.append(" op$kind/v${value.length}")
            // `:status 200` (indexed) is the first field of the section, and a size update must come before every field.
            if (kind != 0 && first && !status) {
                out += bytes(0x88)
                status = true
            }
            when (kind) {
                0 -> {
                    val to =
                        when (random.nextInt(6)) {
                            0 -> 0
                            1 -> model.limit
                            2 -> model.limit + 1
                            3 -> random.nextInt(0, 10_000)
                            4 -> 4096
                            else -> random.nextInt(0, model.limit + 1)
                        }
                    out += int(5, 0x20, to)
                    if (!first || to > model.limit) return Block(out, fields, true, trace.toString())
                    model.resize(to)
                    continue // a size update is not a field, and leaves the block "at its start"
                }
                1, 2 -> {
                    out += int(6, 0x40, 0) + string(name) + string(value)
                    fields.add(name to value)
                    model.insert(name, value)
                }
                3 -> {
                    val d = if (random.nextInt(10) == 0) dynamic + 1 + random.nextInt(3) else 1 + random.nextInt(maxOf(dynamic, 1))
                    out += int(6, 0x40, 61 + d) + string(value)
                    if (d > dynamic) return Block(out, fields, true, trace.toString())
                    val named = model.table[d - 1].first
                    fields.add(named to value)
                    model.insert(named, value)
                }
                4 -> {
                    out += int(4, 0x00, 0) + string(name) + string(value)
                    fields.add(name to value)
                }
                5 -> {
                    out += int(4, 0x10, 0) + string(name) + string(value)
                    fields.add(name to value)
                }
                else -> {
                    val d = if (random.nextInt(10) == 0) dynamic + 1 + random.nextInt(3) else 1 + random.nextInt(maxOf(dynamic, 1))
                    out += int(7, 0x80, 61 + d)
                    if (d > dynamic) return Block(out, fields, true, trace.toString())
                    fields.add(model.table[d - 1])
                }
            }
            first = false
            if (out.size > 12_000) break
        }
        if (!status) out += bytes(0x88)
        return Block(out, fields, false, trace.toString())
    }

    // Where a decoder of its own stops on the same blocks, for a failure's message.
    private fun replay(
        sent: List<ByteArray>,
        setting: Int,
    ): String {
        val decoder = HpackDecoder(maxOf(setting, 4096), HeadLimits.Default, BufferFactory.managed())
        return sent.mapIndexed { i, b -> "block$i=" + decoder.decode(buffer(b), 0, b.size, HpackDecoder.RAW) }.joinToString(" ")
    }

    private fun run(
        setting: Int,
        seed: Int,
    ) {
        val random = Random(seed * 31 + setting)
        val model = Model(setting)
        val rig = Rig(settings = H2Settings.Default.withHeaderTableSize(setting.bytes), hello = settings())
        rig.frames()
        val blocks = random.nextInt(2, 14)
        val ackAt = random.nextInt(0, blocks + 1)
        var stream = 1
        val sent = ArrayList<ByteArray>()
        for (n in 0 until blocks) {
            if (n == ackAt) {
                rig.feed(settingsAck)
                model.acknowledged()
            }
            rig.open(request(Method.Get, "/", "host" to "h"))
            rig.frames()
            val block = block(random, model)
            rig.log.clear()
            rig.feed(headers(stream, END_STREAM, block.bytes))
            val frames = rig.frames()
            sent.add(block.bytes)
            val say = "setting=$setting seed=$seed block=$n/$blocks ack@$ackAt"
            if (block.broken) {
                assertEquals(
                    H2Code.CompressionError.wire,
                    rig.goAwayCode(frames),
                    "$say: an index or size the rules refuse ends the connection",
                )
                return
            }
            assertEquals(
                -1L,
                rig.goAwayCode(frames),
                "$say: the connection stands; ${block.trace}; bytes=${block.bytes.size}; ${replay(sent, setting)}",
            )
            val shown = block.fields.joinToString(", ") { it.first + "=" + it.second }
            assertTrue(rig.log.isNotEmpty(), say)
            assertEquals("s head 200 [$shown]", rig.log.first(), say)
            stream += 2
        }
    }

    @Test
    fun anyTableSizeWeAdvertiseAndAnyBlockThePeerMayWriteBeforeOrAfterTheAcknowledgement() {
        for (setting in intArrayOf(0, 1, 100, 1024, 4095, 4096, 4097, 8192)) {
            for (seed in 0 until 60) run(setting, seed)
        }
    }

    @Test
    fun aTableBelowTheDefaultStillTakesTheDefaultSizeUntilTheAcknowledgement() {
        // 4096 octets of entries in a table advertised as 1024: the peer may do that until it has our SETTINGS acknowledged.
        val rig = Rig(settings = H2Settings.Default.withHeaderTableSize(1024.bytes), hello = settings())
        rig.frames()
        var stream = 1
        val values = List(6) { "v".repeat(600) + it }
        for (v in values) {
            rig.open(request(Method.Get, "/", "host" to "h"))
            rig.feed(headers(stream, END_STREAM, status200, int(6, 0x40, 0) + string("x-n") + string(v)))
            stream += 2
        }
        // The first of the six entries (632 octets each, 3792 in all) is still there at dynamic index 6.
        rig.open(request(Method.Get, "/", "host" to "h"))
        rig.log.clear()
        rig.feed(headers(stream, END_STREAM, status200, int(7, 0x80, 61 + 6)))
        assertEquals(-1L, rig.goAwayCode(rig.frames()))
        assertEquals("s head 200 [x-n=${values[0]}]", rig.log.first())
    }
}
