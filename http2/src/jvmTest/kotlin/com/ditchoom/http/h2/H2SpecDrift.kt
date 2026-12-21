package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.http.h2.testkit.H2SpecFixtures
import com.ditchoom.sansio.testkit.conformance.CaseId
import java.io.File

/**
 * Whether the committed fixtures still say what the pinned h2spec sends. A fixture is stale when the tool's own verdict, the number
 * of connections it made or the frames the tool sent on any of them differ from a fresh capture (see [signature]); what OUR server wrote back is not
 * compared (a server that grows a SETTINGS value is not drift, the fixture is paced by frames). A stale fixture fails the lane with
 * "fixture stale", and the fresh capture is written to the directory `H2SPEC_FRESH_DIR` names, which the workflow uploads as an
 * artifact for a person to commit with `fixtures update h2spec`. Nothing here commits, and nothing records on its own.
 */
internal object H2SpecDrift {
    /** Why [fresh] (the capture of [id]) is not what the fixture of [id] holds, or null when it is. */
    fun staleReason(
        id: CaseId.H2Spec,
        fresh: ReadBuffer,
    ): String? {
        val committed = H2SpecFixtures.fixture(id)
        val now = H2SpecFixtures.parse(H2SpecFixtures.fileName(id), fresh)
        if (now.verdict != committed.verdict) return "the tool now says ${now.verdict} (fixture: ${committed.verdict})"
        if (now.connections.size != committed.connections.size) {
            return "the tool now makes ${now.connections.size} connection(s) (fixture: ${committed.connections.size})"
        }
        return sameFrames(committed.connections, now.connections)
    }

    /**
     * What the tool sent on [c], as the frames it was made of. The tool writes the port of ITS socket, an ephemeral one, into every
     * request's `:authority` (`127.0.0.1:60674`), so a header block (a HEADERS or PUSH_PROMISE with the CONTINUATIONs that finish it)
     * is compared by the fields HPACK decodes it to, `:authority` left out; every other frame is compared by its bytes. A block
     * HPACK cannot decode (the cases that send a bad one) is compared by its frame header alone.
     */
    internal fun signature(c: com.ditchoom.http.h2.testkit.H2Connection): List<String> {
        val all = ArrayList<Byte>()
        for (part in c.stream()) while (part.hasRemaining()) all += part.readByte()
        val bytes = all.toByteArray()
        val out = ArrayList<String>()
        var at = 0
        if (bytes.size >= PREFACE.size && PREFACE.indices.all { bytes[it] == PREFACE[it] }) {
            out += "preface"
            at = PREFACE.size
        }
        var decoder = HpackDecoder(4096, com.ditchoom.http.HeadLimits.Default, BufferFactory.managed())
        var block: java.io.ByteArrayOutputStream? = null
        var blockHead = ""

        fun finish(flags: Int) {
            val fragment = block?.toByteArray() ?: return
            block = null
            val r = decoder.decode(buffer(fragment), 0, fragment.size, HpackDecoder.RAW)
            if (r == HpackDecoder.OK) {
                val f = decoder.fields
                val fields =
                    (0 until f.size).joinToString(",") { i ->
                        val v = f.value(i)
                        val name = f.name(i).text
                        name + "=" + if (name == ":authority") "*" else v.readText(v.remaining())
                    }
                out += "$blockHead/$fields"
            } else {
                out += "$blockHead/undecodable"
                decoder = HpackDecoder(4096, com.ditchoom.http.HeadLimits.Default, BufferFactory.managed())
            }
        }
        while (at < bytes.size) {
            if (bytes.size - at < 9) {
                out += "cut"
                break
            }
            val n = ((bytes[at].toInt() and 0xFF) shl 16) or ((bytes[at + 1].toInt() and 0xFF) shl 8) or (bytes[at + 2].toInt() and 0xFF)
            val type = bytes[at + 3].toInt() and 0xFF
            val flags = bytes[at + 4].toInt() and 0xFF
            val head = "$type/$flags/${hex(bytes.copyOfRange(at + 5, at + 9))}"
            if (bytes.size - at - 9 < n) {
                out += "cut:$type"
                break
            }
            val payload = bytes.copyOfRange(at + 9, at + 9 + n)
            at += 9 + n
            when {
                block == null && (type == HEADERS || type == PUSH_PROMISE || type == CONTINUATION) -> {
                    block = java.io.ByteArrayOutputStream()
                    blockHead = "$type/${flags and END_STREAM}/${head.substringAfterLast('/', "").ifEmpty { head.split('/')[2] }}"
                    block!!.write(if (type == CONTINUATION) payload else fragmentOf(type, flags, payload))
                    if (flags and END_HEADERS != 0) finish(flags)
                }
                block != null && type == CONTINUATION -> {
                    block!!.write(payload)
                    if (flags and END_HEADERS != 0) finish(flags)
                }
                else -> out += "$head/${hex(payload)}"
            }
        }
        if (block != null) out += "$blockHead/open"
        return out
    }

    // The header-block fragment of a HEADERS or PUSH_PROMISE payload: without its pad length, its priority fields or its promised id.
    private fun fragmentOf(
        type: Int,
        flags: Int,
        payload: ByteArray,
    ): ByteArray {
        var from = 0
        var pad = 0
        if (flags and PADDED != 0 && payload.isNotEmpty()) {
            pad = payload[0].toInt() and 0xFF
            from = 1
        }
        if (type == PUSH_PROMISE) from += 4
        if (type == HEADERS && flags and PRIORITY != 0) from += 5
        val to = payload.size - pad
        return if (from <= to) payload.copyOfRange(from, to) else ByteArray(0)
    }

    private fun hex(b: ByteArray): String = b.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private val PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".encodeToByteArray()
    private const val HEADERS = 1
    private const val PUSH_PROMISE = 5
    private const val CONTINUATION = 9
    private const val END_STREAM = 1
    private const val END_HEADERS = 4
    private const val PADDED = 8
    private const val PRIORITY = 0x20

    /**
     * Whether what the tool sent now is what the fixture holds. The connections are compared as a set (the tool opens two at once in four
     * cases, and which one our server accepts first is a race), and each by the frames it sent up to where the SHORTER of the two ends:
     * a server that closes a connection early does not receive the rest of what the tool wrote, and that is the server's reaction, not
     * the tool's change.
     */
    internal fun sameFrames(
        fixture: List<com.ditchoom.http.h2.testkit.H2Connection>,
        now: List<com.ditchoom.http.h2.testkit.H2Connection>,
    ): String? {
        val a = fixture.map { signature(it) }.sortedBy { it.joinToString("|") }
        val b = now.map { signature(it) }.sortedBy { it.joinToString("|") }
        for (i in a.indices) {
            val x = a[i]
            val y = b[i]
            val common = minOf(x.size, y.size)
            for (k in 0 until common) {
                if (x[k] == y[k]) continue
                // a frame the server's close cut short in one of them is the same frame as far as it went
                if (x[k].startsWith("cut") || y[k].startsWith("cut")) continue
                // a header block the server's close left open in one of them: the same block as far as its head
                if (x[k].endsWith("/open") && y[k].startsWith(x[k].removeSuffix("open"))) continue
                if (y[k].endsWith("/open") && x[k].startsWith(y[k].removeSuffix("open"))) continue
                return "connection ${i + 1}: frame ${k + 1} is now ${y[k].take(80)}, the fixture has ${x[k].take(80)}"
            }
        }
        return null
    }

    /**
     * Holds every run of [fresh] to its fixture; throws AssertionError "fixture stale: ..." naming each case and why, after writing the
     * fresh files of the stale cases (all of them, so a person can commit the whole set) into [freshDir] when it is given.
     */
    fun check(
        fresh: List<H2SpecCapture.CaseRun>,
        freshDir: File?,
    ) {
        val stale = ArrayList<String>()
        for (run in fresh) {
            val reason = staleReason(run.id, run.file.also { it.position(0) }) ?: continue
            stale += "${run.id.source}: $reason"
        }
        if (stale.isEmpty()) return
        if (freshDir != null) {
            for (run in fresh) {
                val file = File(freshDir, H2SpecCapture.fileName(run.id))
                file.parentFile.mkdirs()
                run.file.position(0)
                file.writeBytes(ByteArray(run.file.remaining()) { run.file.readByte() })
            }
        }
        throw AssertionError(
            "fixture stale: ${stale.size} case(s) of h2spec no longer match http2-testkit/fixtures/h2spec" +
                (
                    if (freshDir !=
                        null
                    ) {
                        " (the fresh capture of all ${fresh.size} is in ${freshDir.path}, uploaded as an artifact)"
                    } else {
                        ""
                    }
                ) +
                ":\n" + stale.joinToString("\n") +
                "\nrun `fixtures update h2spec` (H2SPEC_FIXTURES_UPDATE=http2-testkit/fixtures/h2spec, then scripts/conformance/h2spec_fixtures_holder.py) and review the diff",
        )
    }
}
