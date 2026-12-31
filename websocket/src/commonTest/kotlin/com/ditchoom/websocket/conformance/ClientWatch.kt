package com.ditchoom.websocket.conformance

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.websocket.Growable
import com.ditchoom.websocket.WsInflater
import com.ditchoom.websocket.buffer
import com.ditchoom.websocket.newInflater

/**
 * What the client of one [row] wrote, read as the fuzzingserver reads it: its frames put together into Autobahn's `received` list
 * ([events]) and its first close. Fed the bytes the client wrote, whether a carrier's output (the in-process run) or a real
 * connection's (the loopback run), so that both are judged ([judge]) on the same reading.
 */
internal class ClientWatch(
    private val row: AutobahnRow,
) {
    /** Autobahn's `received` list: echoed messages, pongs, and the case's own timeouts, in order. */
    val events = ArrayList<Ev>()

    /** The first close frame the client wrote, or null while it has written none. */
    var clientClose: ClientClose? = null
        private set
    private var assembling: Boolean? = null
    private var assembled = ByteArray(0)
    private var assembledSize = 0

    /** Takes the next bytes the client wrote, cut anywhere. */
    fun feed(bytes: ByteArray) = stream.feed(bytes)

    private val stream =
        ClientStream(
            object : FrameSink {
                private var opcode = 0
                private var control = ByteArray(0)
                private var controlSize = 0

                override fun begin(
                    opcode: Int,
                    fin: Boolean,
                    rsv1: Boolean,
                    length: Long,
                ) {
                    this.opcode = opcode
                    finLast = fin
                    if (opcode == 1 || opcode == 2) {
                        msgRsv1 = rsv1
                        assembling = opcode == 2
                        assembledSize = 0
                        digest = DIGEST_BASIS
                        digested = 0L
                    }
                    controlSize = 0
                    if (opcode >= 8 && control.size < length) control = ByteArray(length.toInt())
                }

                override fun payload(
                    bytes: ByteArray,
                    offset: Int,
                    length: Int,
                ) {
                    if (opcode >= 8) {
                        bytes.copyInto(control, controlSize, offset, offset + length)
                        controlSize += length
                    } else if (row.bulk != null) {
                        var h = digest
                        for (k in offset until offset + length) h = (h xor (bytes[k].toLong() and 0xFF)) * DIGEST_PRIME
                        digest = h
                        digested += length
                    } else {
                        if (assembledSize + length >
                            assembled.size
                        ) {
                            assembled = assembled.copyOf(maxOf(assembledSize + length, assembled.size * 2))
                        }
                        bytes.copyInto(assembled, assembledSize, offset, offset + length)
                        assembledSize += length
                    }
                }

                override fun end() {
                    when (opcode) {
                        0, 1, 2 -> {
                            if (finLast) {
                                events +=
                                    if (row.deflate != null) {
                                        inflatedDigest()
                                    } else if (row.bulk != null) {
                                        Ev.Digest(assembling == true, digested, digest)
                                    } else {
                                        Ev.Msg(assembling == true, Bytes(assembled.copyOf(assembledSize)))
                                    }
                                assembling = null
                                assembledSize = 0
                            }
                        }

                        9 -> {
                            events += Ev.Ping(Bytes(control.copyOf(controlSize)))
                        }

                        10 -> {
                            events += Ev.Pong(Bytes(control.copyOf(controlSize)))
                        }

                        8 -> {
                            if (clientClose == null) {
                                val code =
                                    if (controlSize >=
                                        2
                                    ) {
                                        (control[0].toInt() and 0xFF shl 8) or (control[1].toInt() and 0xFF)
                                    } else {
                                        null
                                    }
                                clientClose = ClientClose(code, Bytes(control.copyOfRange(minOf(2, controlSize), controlSize)))
                            }
                        }
                    }
                }
            },
        )
    private var finLast = false
    private var msgRsv1 = false
    private val inflater = context(BufferFactory.managed()) { newInflater() }
    var compressedEchoes = 0
        private set
    var plainEchoes = 0
        private set

    /** The echo of a compressed case: inflated (as the server would) if it came with RSV1, and judged by length and hash. */
    private fun inflatedDigest(): Ev {
        val binary = assembling == true
        if (!msgRsv1) {
            plainEchoes++
            var h = DIGEST_BASIS
            for (k in 0 until assembledSize) h = (h xor (assembled[k].toLong() and 0xFF)) * DIGEST_PRIME
            return Ev.Digest(binary, assembledSize.toLong(), h)
        }
        compressedEchoes++
        val out = Growable(BufferFactory.managed(), 1024, Long.MAX_VALUE)
        val withTail = assembled.copyOf(assembledSize + 4)
        byteArrayOf(0, 0, -1, -1).copyInto(withTail, assembledSize)
        check(inflater.inflate(withTail.buffer(), out) == WsInflater.INFLATED) { "the echo does not inflate" }
        var h = DIGEST_BASIS
        for (k in 0 until out.writeAt) h = (h xor (out.buffer[k].toLong() and 0xFF)) * DIGEST_PRIME
        return Ev.Digest(binary, out.writeAt.toLong(), h)
    }

    private var digest = DIGEST_BASIS
    private var digested = 0L
}
