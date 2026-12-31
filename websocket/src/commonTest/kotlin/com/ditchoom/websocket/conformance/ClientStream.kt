package com.ditchoom.websocket.conformance

/** What a [ClientStream] reports: a frame begins, its payload (unmasked) arrives in pieces, it ends. */
internal interface FrameSink {
    fun begin(
        opcode: Int,
        fin: Boolean,
        rsv1: Boolean,
        length: Long,
    )

    fun payload(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    )

    fun end()
}

/**
 * The frames the client writes, read as the bytes come: a frame may end in a later chunk than it began (a 16 MiB echo
 * leaves the carrier in as many pieces as the room it is lent), and its payload is handed on unmasked without being held.
 */
internal class ClientStream(
    private val sink: FrameSink,
) {
    private val head = ByteArray(14)
    private var headHave = 0
    private var left = 0L
    private var masked = false
    private val mask = ByteArray(4)
    private var maskAt = 0

    fun feed(chunk: ByteArray) {
        var i = 0
        while (i < chunk.size) {
            if (left == 0L && headHave < headNeed()) {
                head[headHave++] = chunk[i++]
                if (headHave == headNeed()) open()
                continue
            }
            val n = minOf(left, (chunk.size - i).toLong()).toInt()
            if (masked) {
                // unmask in place: the chunk is ours
                for (k in 0 until n) chunk[i + k] = (chunk[i + k].toInt() xor mask[(maskAt + k) and 3].toInt()).toByte()
                maskAt = (maskAt + n) and 3
            }
            sink.payload(chunk, i, n)
            i += n
            left -= n
            if (left == 0L) close()
        }
    }

    /** How many header bytes the frame being read has, as far as the bytes so far say. */
    private fun headNeed(): Int {
        if (headHave < 2) return 2
        val code = head[1].toInt() and 0x7F
        val ext =
            if (code == 126) {
                2
            } else if (code == 127) {
                8
            } else {
                0
            }
        return 2 + ext + if (head[1].toInt() and 0x80 != 0) 4 else 0
    }

    private fun open() {
        val code = head[1].toInt() and 0x7F
        var at = 2
        var len = code.toLong()
        if (code == 126) {
            len = ((head[2].toInt() and 0xFF) shl 8 or (head[3].toInt() and 0xFF)).toLong()
            at = 4
        } else if (code == 127) {
            len = 0
            for (k in 0 until 8) len = len shl 8 or (head[2 + k].toLong() and 0xFF)
            at = 10
        }
        masked = head[1].toInt() and 0x80 != 0
        if (masked) {
            head.copyInto(mask, 0, at, at + 4)
            maskAt = 0
        }
        sink.begin(head[0].toInt() and 0x0F, head[0].toInt() and 0x80 != 0, head[0].toInt() and 0x40 != 0, len)
        left = len
        if (len == 0L) close()
    }

    private fun close() {
        sink.end()
        headHave = 0
    }
}
