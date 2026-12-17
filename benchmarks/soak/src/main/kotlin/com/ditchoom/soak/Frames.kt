package com.ditchoom.soak

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes

/*
 * The wire format of the soak: every message is a frame, a 32 byte header and a payload whose every byte is a function of
 * (connection, sequence, offset), so either end can check content and order without keeping the bytes it sent.
 *
 *   type:Int  len:Int  conn:Long  seq:Long  extra:Long   then len payload bytes
 *
 * HELLO opens a link and says in `extra` what the server is to do with it (a Plan). DATA carries a payload. BYE ends a link
 * in band: `extra` is how many DATA frames were sent before it and `seq` how many payload bytes, so a graceful end that lost
 * the tail is told from one that did not.
 */

const val HEADER = 32
const val T_HELLO = 1
const val T_DATA = 2
const val T_BYE = 3
const val MAX_LEN = 1 shl 20

/** What the server does with a link, from the HELLO. */
object Plan {
    const val ECHO = 1 // echo every frame
    const val SINK = 2 // verify, echo nothing
    const val SERVER_ENDS = 3 // echo n DATA frames, then BYE and end the way `variant` says
    const val PUSH = 4 // ignore input, push DATA frames until the write fails (or n frames)
    const val SILENT = 5 // read and discard, never answer
    const val SERVER_TIMEOUT = 6 // the client goes silent: the server's own read deadline must pass
    const val NO_READ = 7 // accept and read nothing for a while, so the client's writes block
    const val SERVER_EARLY = 8 // read n frames, then end while the client is still sending
}

/** How the server ends the link for SERVER_ENDS / SERVER_EARLY. */
object Variant {
    const val CLOSE = 0
    const val DOUBLE_CLOSE = 1
    const val ABORT = 2
    const val THROW = 3
}

const val F_EXPECT_BYE = 1 // the client ends gracefully after a BYE: a FIN with no BYE seen is lost data
const val F_EXPECT_RESET = 2 // the client ends with an abort: a reset is the expected end
const val F_ANY_END = 4 // the client ends however it likes (cancel, truncate): no judgement on the end
const val F_HEARTBEAT = 8 // a heartbeat of the watchtower: every DATA frame is a ping the watchtower is told of

fun helloExtra(
    plan: Int,
    variant: Int = 0,
    flags: Int = 0,
    n: Long = 0,
): Long = plan.toLong() or (variant.toLong() shl 8) or (flags.toLong() shl 16) or (n shl 24)

class Header(
    val type: Int,
    val len: Int,
    val conn: Long,
    val seq: Long,
    val extra: Long,
) {
    val plan: Int get() = (extra and 0xFF).toInt()
    val variant: Int get() = ((extra shr 8) and 0xFF).toInt()
    val flags: Int get() = ((extra shr 16) and 0xFF).toInt()
    val n: Long get() = extra ushr 24

    override fun toString() = "Header(type=$type len=$len conn=$conn seq=$seq extra=$extra)"
}

private const val GOLDEN = -0x61c8864680b583ebL

fun mix(z0: Long): Long {
    var z = z0
    z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
    z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
    return z xor (z ushr 31)
}

fun seedOf(
    conn: Long,
    seq: Long,
): Long = mix(conn * GOLDEN + seq + 1)

fun wordAt(
    seed: Long,
    k: Long,
): Long = mix(seed + k * GOLDEN)

private val appBuffers = BufferFactory.Default

/** One whole frame, ready to read; the caller frees it. A payload is filled from the pattern. */
fun buildFrame(
    type: Int,
    conn: Long,
    seq: Long,
    len: Int,
    extra: Long,
): PlatformBuffer {
    val buf = appBuffers.allocate((HEADER + len).bytes)
    buf.writeInt(type)
    buf.writeInt(len)
    buf.writeLong(conn)
    buf.writeLong(seq)
    buf.writeLong(extra)
    if (type == T_DATA) {
        val seed = seedOf(conn, seq)
        var k = 0L
        var left = len
        while (left >= 8) {
            buf.writeLong(wordAt(seed, k++))
            left -= 8
        }
        if (left > 0) {
            val w = wordAt(seed, k)
            for (i in 0 until left) buf.writeByte((w ushr (56 - 8 * i)).toByte())
        }
    }
    buf.resetForRead()
    return buf
}

/**
 * Feeds on whatever bytes arrive, in any split, and checks them: header by [onHeader] (answer a complaint, or null), payload
 * against the pattern. After a complaint the stream is [broken]: nothing more is judged, since every later byte would be.
 */
class FrameVerifier(
    private val who: String,
    private val onHeader: (Header) -> String?,
    private val onFrame: (Header) -> Unit,
) {
    private val hdr = ByteArray(HEADER)
    private var fill = 0
    private var cur: Header? = null
    private var pos = 0L
    private var seed = 0L
    var broken = false
        private set
    var bytesSeen = 0L
        private set

    /** True between a header's first byte and its frame's last. */
    val inFrame: Boolean get() = fill > 0 || cur != null

    private fun complain(what: String) {
        if (!broken) Failures.record("CORRUPT", "$who: $what")
        broken = true
    }

    fun feed(b: ReadBuffer) {
        bytesSeen += b.remaining()
        if (broken) {
            b.position(b.limit())
            return
        }
        while (b.remaining() > 0) {
            val h = cur
            if (h == null) {
                while (fill < HEADER && b.remaining() > 0) hdr[fill++] = b.readByte()
                if (fill < HEADER) return
                val header = parse()
                fill = 0
                if (header.len < 0 || header.len > MAX_LEN || header.type !in T_HELLO..T_BYE) {
                    complain(
                        "bad header $header ($bytesSeen bytes fed so far incl. this chunk), first $HEADER bytes ${hdr.joinToString(
                            "",
                        ) { "%02x".format(it) }}",
                    )
                    b.position(b.limit())
                    return
                }
                val problem = onHeader(header)
                if (problem != null) {
                    complain("$problem at $header")
                    b.position(b.limit())
                    return
                }
                if (header.len == 0) {
                    onFrame(header)
                } else {
                    cur = header
                    pos = 0
                    seed = seedOf(header.conn, header.seq)
                }
            } else {
                val n = minOf(b.remaining().toLong(), h.len - pos).toInt()
                if (h.type != T_DATA) {
                    b.position(b.position() + n)
                } else if (!payload(b, h, n)) {
                    b.position(b.limit())
                    return
                }
                pos += n
                if (pos == h.len.toLong()) {
                    cur = null
                    onFrame(h)
                }
            }
        }
    }

    private fun payload(
        b: ReadBuffer,
        h: Header,
        n: Int,
    ): Boolean {
        var p = pos
        var left = n
        while (left > 0) {
            val inWord = (p % 8).toInt()
            if (inWord == 0 && left >= 8) {
                val got = b.readLong()
                val want = wordAt(seed, p / 8)
                if (got != want) return mismatch(h, p, want, got)
                p += 8
                left -= 8
            } else {
                val want = (wordAt(seed, p / 8) ushr (56 - 8 * inWord)).toByte()
                val got = b.readByte()
                if (got != want) return mismatch(h, p, want.toLong(), got.toLong())
                p += 1
                left -= 1
            }
        }
        return true
    }

    private fun mismatch(
        h: Header,
        at: Long,
        want: Long,
        got: Long,
    ): Boolean {
        complain(
            "payload differs at offset $at of conn=${h.conn} seq=${h.seq} len=${h.len}: want ${want.toString(16)} got ${got.toString(16)}",
        )
        return false
    }

    private fun parse(): Header {
        fun long(at: Int): Long {
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (hdr[at + i].toLong() and 0xFF)
            return v
        }

        val type =
            ((hdr[0].toInt() and 0xFF) shl 24) or ((hdr[1].toInt() and 0xFF) shl 16) or ((hdr[2].toInt() and 0xFF) shl 8) or
                (hdr[3].toInt() and 0xFF)
        val len =
            ((hdr[4].toInt() and 0xFF) shl 24) or ((hdr[5].toInt() and 0xFF) shl 16) or ((hdr[6].toInt() and 0xFF) shl 8) or
                (hdr[7].toInt() and 0xFF)
        return Header(type, len, long(8), long(16), long(24))
    }
}
