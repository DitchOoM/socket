package com.ditchoom.websocket.conformance

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.websocket.Growable
import com.ditchoom.websocket.PerMessageDeflate
import com.ditchoom.websocket.buffer
import com.ditchoom.websocket.newDeflater
import com.ditchoom.websocket.serverFrame
import kotlin.random.Random
import com.ditchoom.sansio.testkit.conformance.Script as KitScript
import com.ditchoom.sansio.testkit.conformance.Step as KitStep

/*
 * Autobahn|Testsuite sections 12 and 13 (permessage-deflate, RFC 7692) against our client: the fuzzingserver echoes 1000
 * compressed messages of 16 to 131072 octets cut from a test file, in 18 sizes (some auto-fragmented), and the client's
 * echo of each is inflated and compared with what was sent. 12.1-12.5 are five test files with the default accept;
 * 13.1-13.7 are one file (JSON) under the seven accepts of `case12_x_x.py`: no parameters, `client_no_context_takeover`,
 * `client_max_window_bits` 9 and 15, and the three combinations.
 *
 * The testsuite's own test files are not copied here (a Lena bitmap, a PDF, a Gutenberg text): each is stood in for by a
 * file of the same size and kind written from a seeded generator ([testFile]), so what is compressed is the same sort of
 * bytes, deterministic on every platform. The messages are the testsuite's own sliding window over the file. The count of
 * messages is scaled with the size so a case moves about 256 KiB ([messagesFor]) where the testsuite moves up to 128 MiB:
 * the window of 32 KiB is still run past by every size, which is what context takeover is about; the full volume runs in
 * the real-Autobahn cross-check.
 */

/** A test file: [bytes] long [size], [binary] when the testsuite sends it as binary messages. */
internal class TestFile(
    val size: Int,
    val binary: Boolean,
    private val make: (Random, Int) -> ByteArray,
    private val seed: Int,
) {
    val bytes: ByteArray by lazy { make(Random(seed), size).also { check(it.size == size) } }
}

private val words =
    (
        "der die das und nicht ich du er sie es wir ihr mit von zu in auf fuer an bei nach aus Faust Gretchen Mephisto Studierzimmer " +
            "Himmel Erde Geist Natur Herz Liebe Nacht Tag Stunde Augenblick verweile doch du bist so schoen Wissenschaft Philosophie " +
            "Juristerei Medizin Theologie leider durchaus studiert muehen heisse Magister Doktor Narr arm wie zuvor schlauer"
    ).split(' ')

private fun prose(
    random: Random,
    size: Int,
): ByteArray {
    val out = StringBuilder()
    while (out.length < size) {
        out.append(words[random.nextInt(words.size)])
        out.append(if (random.nextInt(9) == 0) ",\n" else " ")
    }
    return out.substring(0, size).encodeToByteArray()
}

private fun json(
    random: Random,
    size: Int,
): ByteArray {
    val out = StringBuilder("[")
    var id = 0
    while (out.length < size) {
        out.append("{\"id\":${id++},\"name\":\"${words[random.nextInt(words.size)]}-${random.nextInt(1000)}\",")
        out.append(
            "\"score\":${random.nextInt(100000) / 100.0},\"tags\":[\"${words[random.nextInt(words.size)]}\",\"x${random.nextInt(50)}\"],",
        )
        out.append("\"active\":${random.nextBoolean()},\"nested\":{\"a\":${random.nextInt(10)},\"b\":null}},\n")
    }
    return out.substring(0, size).encodeToByteArray()
}

private fun html(
    random: Random,
    size: Int,
): ByteArray {
    val out = StringBuilder("<!DOCTYPE html><html><head><title>t</title></head><body>\n")
    while (out.length < size) {
        out.append("<div class=\"c${random.nextInt(20)}\"><h2>${words[random.nextInt(words.size)]}</h2><p>")
        repeat(4 + random.nextInt(8)) { out.append(words[random.nextInt(words.size)]).append(' ') }
        out.append("<a href=\"/p/${random.nextInt(500)}\">more</a></p></div>\n")
    }
    return out.substring(0, size).encodeToByteArray()
}

/** A 512 x 512 grey bitmap: a header and rows of a smooth picture with a little noise. */
private fun bitmap(
    random: Random,
    size: Int,
): ByteArray {
    val out = ByteArray(size)
    for (i in 0 until minOf(54, size)) {
        out[i] =
            (
                if (i == 0) {
                    'B'.code
                } else if (i == 1) {
                    'M'.code
                } else {
                    0
                }
            ).toByte()
    }
    for (i in 54 until size) {
        val x = (i - 54) % 512
        val y = (i - 54) / 512
        out[i] = (((x * 3 + y * 2) / 5) % 256 + random.nextInt(12) - 6).toByte()
    }
    return out
}

/** A PDF's shape: text objects and compressed streams, which do not compress. */
private fun pdf(
    random: Random,
    size: Int,
): ByteArray {
    val out = ByteArray(size)
    var at = 0
    while (at < size) {
        val head = "\n%%obj ${at}\n<< /Type /Page /Length ${random.nextInt(9000)} >>\nstream\n".encodeToByteArray()
        head.copyInto(out, at, 0, minOf(head.size, size - at))
        at += head.size
        val stream = minOf(size - at, 2000 + random.nextInt(6000))
        for (i in 0 until stream) out[at + i] = random.nextInt(256).toByte()
        at += stream
    }
    return out
}

/** The testsuite's files by their `WS_COMPRESSION_TESTDATA_KEYS` order (12.1 to 12.5), and the JSON of 13.x. */
internal val testFiles: List<TestFile> =
    listOf(
        TestFile(194056, false, ::json, 1), // json_data1
        TestFile(263222, true, ::bitmap, 2), // lena512
        TestFile(222218, true, ::prose, 3), // gutenberg_faust
        TestFile(263527, false, ::html, 4), // html_data1
        TestFile(1042328, true, ::pdf, 5), // ooms
    )

/** (payload length, auto-fragment size), the testsuite's `MSG_SIZES`; every case sends 1000 messages there. */
internal val deflateSizes: List<Pair<Int, Int>> =
    listOf(
        16 to 0,
        64 to 0,
        256 to 0,
        1024 to 0,
        4096 to 0,
        8192 to 0,
        16384 to 0,
        32768 to 0,
        65536 to 0,
        131072 to 0,
        8192 to 256,
        16384 to 256,
        32768 to 256,
        65536 to 256,
        131072 to 256,
        131072 to 1024,
        131072 to 4096,
        131072 to 32768,
    )

/** How many of the testsuite's 1000 messages a case sends here: about 256 KiB of them, 3 at the least. */
internal fun messagesFor(length: Int): Int = minOf(1000, maxOf(3, 256 * 1024 / length))

/**
 * One case of 12 or 13: [count] messages of [length] octets cut from [file], each server-deflated in a 15-bit window with the
 * context kept, in frames of at most [fragment] octets (0: one frame), under the 101's extension [response]. [clientBits]
 * and [clientReset] are what that response asks of the client's own deflater.
 */
internal class Deflated(
    val file: TestFile,
    val length: Int,
    val count: Int,
    val fragment: Int,
    val response: String,
    val clientBits: Int,
    val clientReset: Boolean,
) {
    /** The server's wire for every message, in order: each its frames, the context kept from one to the next. */
    fun wires(): List<ByteArray> {
        val deflater = context(BufferFactory.managed()) { newDeflater(PerMessageDeflate.Default.level, 15) }
        val wires = ArrayList<ByteArray>(count)
        val data = file.bytes
        var from = 0
        repeat(count) {
            // In blocks: a debug binary takes byte by byte longer than the compression itself.
            val bytes = ByteArray(length)
            var filled = 0
            while (filled < length) {
                val run = minOf(length - filled, data.size - from)
                data.copyInto(bytes, filled, from, from + run)
                filled += run
                from = (from + run) % data.size
            }
            val out = Growable(BufferFactory.managed(), 1024, Long.MAX_VALUE)
            check(deflater.deflate(bytes.buffer(), out, flush = true))
            val all = ByteArray(out.writeAt) { out.buffer[it] }
            val z = all.copyOf(all.size - 4)
            val opcode = if (file.binary) 2 else 1
            val wire = ArrayList<ByteArray>()
            if (fragment == 0 || z.size <= fragment) {
                wire += serverFrame(opcode, z, rsv1 = true)
            } else {
                var at = 0
                while (at < z.size) {
                    val to = minOf(z.size, at + fragment)
                    wire += serverFrame(if (at == 0) opcode else 0, z.copyOfRange(at, to), fin = to == z.size, rsv1 = at == 0)
                    at = to
                }
            }
            wires += wire.fold(ByteArray(0)) { a, b -> a + b }
        }
        return wires
    }

    /** The expected echoes, each by length and hash, made when asked for and kept. */
    val expected: List<Ev> =
        object : AbstractList<Ev>() {
            private val made = arrayOfNulls<Ev>(count)
            private var nextFrom = 0
            private var nextIndex = 0

            override val size: Int get() = count

            override fun get(index: Int): Ev {
                while (nextIndex <= index) {
                    val data = file.bytes
                    var h = DIGEST_BASIS
                    for (k in 0 until length) h = (h xor (data[(nextFrom + k) % data.size].toLong() and 0xFF)) * DIGEST_PRIME
                    made[nextIndex++] = Ev.Digest(file.binary, length.toLong(), h)
                    nextFrom = (nextFrom + length) % data.size
                }
                return made[index]!!
            }
        }
}

private fun deflateRow(
    id: String,
    what: String,
    d: Deflated,
) = AutobahnRow(
    AutobahnId.of(id),
    what,
    emptyList(),
    Tail.Drop,
    true,
    Expect(d.expected, emptyList(), CloseExpect.Required(true, listOf(1000), true)),
    deflate = d,
)

/** The 13.x accepts: what each asks of the client's deflater (`client_no_context_takeover`, `client_max_window_bits`). */
private val accepts: List<Triple<String, Int, Boolean>> =
    listOf(
        Triple("permessage-deflate", 15, false),
        Triple("permessage-deflate; client_no_context_takeover", 15, true),
        Triple("permessage-deflate; client_max_window_bits=9", 9, false),
        Triple("permessage-deflate; client_max_window_bits=15", 15, false),
        Triple("permessage-deflate; client_no_context_takeover; client_max_window_bits=9", 9, true),
        Triple("permessage-deflate; client_no_context_takeover; client_max_window_bits=15", 15, true),
        // accept7 answers a client that offers client_max_window_bits the way accept5 does
        Triple("permessage-deflate; client_no_context_takeover; client_max_window_bits=9", 9, true),
    )

internal val autobahnRows12: List<AutobahnRow> by lazy {
    buildList {
        testFiles.forEachIndexed { j, file ->
            deflateSizes.forEachIndexed { i, (length, fragment) ->
                val d = Deflated(file, length, messagesFor(length), fragment, "permessage-deflate", 15, false)
                add(deflateRow("12.${j + 1}.${i + 1}", "1000 compressed messages of $length, auto-fragment $fragment (file ${j + 1}).", d))
            }
        }
    }
}

internal val autobahnRows13: List<AutobahnRow> by lazy {
    buildList {
        accepts.forEachIndexed { j, (response, bits, reset) ->
            deflateSizes.forEachIndexed { i, (length, fragment) ->
                val d = Deflated(testFiles[0], length, messagesFor(length), fragment, response, bits, reset)
                add(deflateRow("13.${j + 1}.${i + 1}", "1000 compressed messages of $length, auto-fragment $fragment, $response.", d))
            }
        }
    }
}

/** The script of [d]: each message's wire, then the wait for its echo before the next. Made when first asked for, once. */
internal fun deflateScript(d: Deflated): KitScript {
    val steps: List<KitStep> by lazy {
        buildList {
            val wires = d.wires()
            wires.forEachIndexed { i, wire ->
                if (i > 0) add(KitStep.Advance(WAIT))
                add(KitStep.Peer(wire.buffer()))
            }
        }
    }
    return KitScript(
        object : AbstractList<KitStep>() {
            override val size: Int get() = steps.size

            override fun get(index: Int): KitStep = steps[index]
        },
    )
}
