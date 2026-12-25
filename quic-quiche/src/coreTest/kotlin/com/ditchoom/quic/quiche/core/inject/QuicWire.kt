package com.ditchoom.quic.quiche.core.inject

/** QUIC variable-length integers (RFC 9000 §16) and the frames a forged packet carries. */
object QuicWire {
    /** [value] as the shortest variable-length integer that holds it. */
    fun varint(value: Long): ByteArray {
        require(value in 0..MAX_VARINT) { "$value is not a QUIC variable-length integer" }
        return when {
            value < 1L shl 6 -> byteArrayOf(value.toByte())
            value < 1L shl 14 -> byteArrayOf((0x40 or (value shr 8).toInt()).toByte(), value.toByte())
            value < 1L shl 30 -> ByteArray(4) { (value ushr (8 * (3 - it))).toByte() }.also { it[0] = (it[0].toInt() or 0x80).toByte() }
            else -> ByteArray(8) { (value ushr (8 * (7 - it))).toByte() }.also { it[0] = (it[0].toInt() or 0xC0).toByte() }
        }
    }

    /** The variable-length integer at [at] in [bytes]: its value and its encoded length. */
    fun readVarint(
        bytes: ByteArray,
        at: Int,
    ): Pair<Long, Int> {
        require(at < bytes.size) { "no variable-length integer at $at in ${bytes.size} bytes" }
        val length = 1 shl ((bytes[at].toInt() and 0xff) shr 6)
        require(at + length <= bytes.size) { "a $length-byte variable-length integer at $at is cut by the ${bytes.size}-byte end" }
        var value = bytes[at].toLong() and 0x3f
        for (i in 1 until length) value = (value shl 8) or (bytes[at + i].toLong() and 0xff)
        return value to length
    }

    /** [count] PADDING frames (RFC 9000 §19.1). */
    fun padding(count: Int): ByteArray = ByteArray(count)

    /**
     * An ACK frame (RFC 9000 §19.3) that acknowledges the single packet number [largest]: no gap ranges, a delay of zero.
     */
    fun ack(largest: Long): ByteArray = byteArrayOf(0x02) + varint(largest) + varint(0) + varint(0) + varint(0)

    /** A CRYPTO frame (RFC 9000 §19.6) carrying [data] at [offset] of the crypto stream. */
    fun crypto(
        offset: Long,
        data: ByteArray,
    ): ByteArray = byteArrayOf(0x06) + varint(offset) + varint(data.size.toLong()) + data

    /**
     * A STREAM frame (RFC 9000 §19.8) on [streamId] whose length field promises [promised] bytes while only [carried] follow:
     * a frame cut short by the end of its packet (§12.4).
     */
    fun streamCutShort(
        streamId: Long,
        promised: Int,
        carried: Int,
    ): ByteArray {
        require(carried < promised) { "a frame cut short carries fewer bytes ($carried) than it promises ($promised)" }
        return byteArrayOf(0x0a) + varint(streamId) + varint(promised.toLong()) + ByteArray(carried) { 'x'.code.toByte() }
    }

    /**
     * A STREAM frame (RFC 9000 §19.8) on [streamId] carrying [data] at [offset]; the offset and length fields are always
     * written (type 0x0a, 0x0e with the FIN bit 0x01 added for [fin]).
     */
    fun stream(
        streamId: Long,
        offset: Long,
        data: ByteArray,
        fin: Boolean = false,
    ): ByteArray = byteArrayOf((0x0e or if (fin) 1 else 0).toByte()) + varint(streamId) + varint(offset) + varint(data.size.toLong()) + data

    /** A RESET_STREAM frame (RFC 9000 §19.4). */
    fun resetStream(
        streamId: Long,
        errorCode: Long = 0,
        finalSize: Long = 0,
    ): ByteArray = byteArrayOf(0x04) + varint(streamId) + varint(errorCode) + varint(finalSize)

    /** A STOP_SENDING frame (RFC 9000 §19.5). */
    fun stopSending(
        streamId: Long,
        errorCode: Long = 0,
    ): ByteArray = byteArrayOf(0x05) + varint(streamId) + varint(errorCode)

    /** A NEW_TOKEN frame (RFC 9000 §19.7). */
    fun newToken(token: ByteArray): ByteArray = byteArrayOf(0x07) + varint(token.size.toLong()) + token

    /** A MAX_STREAM_DATA frame (RFC 9000 §19.10). */
    fun maxStreamData(
        streamId: Long,
        maximum: Long,
    ): ByteArray = byteArrayOf(0x11) + varint(streamId) + varint(maximum)

    /** A MAX_STREAMS frame (RFC 9000 §19.11) for bidirectional or unidirectional streams. */
    fun maxStreams(
        maximum: Long,
        bidirectional: Boolean,
    ): ByteArray = byteArrayOf(if (bidirectional) 0x12 else 0x13) + varint(maximum)

    /** A DATA_BLOCKED frame (RFC 9000 §19.12). */
    fun dataBlocked(limit: Long): ByteArray = byteArrayOf(0x14) + varint(limit)

    /** A STREAM_DATA_BLOCKED frame (RFC 9000 §19.13). */
    fun streamDataBlocked(
        streamId: Long,
        limit: Long,
    ): ByteArray = byteArrayOf(0x15) + varint(streamId) + varint(limit)

    /** A STREAMS_BLOCKED frame (RFC 9000 §19.14). */
    fun streamsBlocked(
        limit: Long,
        bidirectional: Boolean,
    ): ByteArray = byteArrayOf(if (bidirectional) 0x16 else 0x17) + varint(limit)

    /** A NEW_CONNECTION_ID frame (RFC 9000 §19.15): the length byte is [connectionId]'s size, whatever it is (0 is out of range). */
    fun newConnectionId(
        sequence: Long,
        retirePriorTo: Long,
        connectionId: ByteArray,
        resetToken: ByteArray = ByteArray(16) { 0x22 },
    ): ByteArray =
        byteArrayOf(0x18) + varint(sequence) + varint(retirePriorTo) + byteArrayOf(connectionId.size.toByte()) + connectionId + resetToken

    /** A RETIRE_CONNECTION_ID frame (RFC 9000 §19.16). */
    fun retireConnectionId(sequence: Long): ByteArray = byteArrayOf(0x19) + varint(sequence)

    /** A PATH_CHALLENGE frame (RFC 9000 §19.17). */
    fun pathChallenge(data: ByteArray = ByteArray(8) { 0x33 }): ByteArray = byteArrayOf(0x1a) + data

    /** A HANDSHAKE_DONE frame (RFC 9000 §19.20). */
    fun handshakeDone(): ByteArray = byteArrayOf(0x1e)

    /** An ACK frame (RFC 9000 §19.3) of [largest] whose first range is [firstRange] long: past zero when it exceeds [largest]. */
    fun ackWithFirstRange(
        largest: Long,
        firstRange: Long,
    ): ByteArray = byteArrayOf(0x02) + varint(largest) + varint(0) + varint(0) + varint(firstRange)

    /** A frame whose type, [type], RFC 9000 §19 does not define (an unknown type is a FRAME_ENCODING_ERROR, §12.4). */
    fun unknownFrame(type: Long): ByteArray = varint(type)

    /** A TLS 1.3 handshake message (RFC 8446 §4): its [type], a 24-bit length and [body]. */
    fun tlsMessage(
        type: Int,
        body: ByteArray = ByteArray(0),
    ): ByteArray = byteArrayOf(type.toByte(), (body.size shr 16).toByte(), (body.size shr 8).toByte(), body.size.toByte()) + body

    /** The TLS handshake message types a forged CRYPTO frame carries (RFC 8446 §4). */
    object TlsMessage {
        const val END_OF_EARLY_DATA = 5
        const val KEY_UPDATE = 24
    }

    /** The transport parameter ids of RFC 9000 §18.2. */
    object ParameterId {
        const val ORIGINAL_DESTINATION_CONNECTION_ID = 0x00L
        const val MAX_IDLE_TIMEOUT = 0x01L
        const val STATELESS_RESET_TOKEN = 0x02L
        const val MAX_UDP_PAYLOAD_SIZE = 0x03L
        const val INITIAL_MAX_STREAMS_BIDI = 0x08L
        const val INITIAL_MAX_STREAMS_UNI = 0x09L
        const val ACK_DELAY_EXPONENT = 0x0aL
        const val MAX_ACK_DELAY = 0x0bL
        const val PREFERRED_ADDRESS = 0x0dL
        const val INITIAL_SOURCE_CONNECTION_ID = 0x0fL
        const val RETRY_SOURCE_CONNECTION_ID = 0x10L
    }

    const val MAX_VARINT: Long = (1L shl 62) - 1
}

/** QUIC transport parameters (RFC 9000 §18) as the ordered list a TLS extension carries; an edit makes a new list. */
class TransportParameters(
    val entries: List<Entry>,
) {
    class Entry(
        val id: Long,
        val value: ByteArray,
    )

    fun has(id: Long): Boolean = entries.any { it.id == id }

    /** These parameters with every entry of [id] removed. */
    fun without(id: Long): TransportParameters = TransportParameters(entries.filter { it.id != id })

    /** These parameters with [id] set to the raw [value]: replaced where it stands, else appended. */
    fun with(
        id: Long,
        value: ByteArray,
    ): TransportParameters =
        if (has(id)) {
            TransportParameters(entries.map { if (it.id == id) Entry(id, value) else it })
        } else {
            TransportParameters(entries + Entry(id, value))
        }

    /** These parameters with [id] set to the integer [value], as an integer parameter is encoded. */
    fun withInteger(
        id: Long,
        value: Long,
    ): TransportParameters = with(id, QuicWire.varint(value))

    fun encode(): ByteArray =
        entries.fold(ByteArray(0)) { acc, e -> acc + QuicWire.varint(e.id) + QuicWire.varint(e.value.size.toLong()) + e.value }

    companion object {
        fun parse(bytes: ByteArray): TransportParameters {
            val entries = mutableListOf<Entry>()
            var p = 0
            while (p < bytes.size) {
                val (id, a) = QuicWire.readVarint(bytes, p)
                p += a
                val (length, b) = QuicWire.readVarint(bytes, p)
                p += b
                entries += Entry(id, bytes.copyOfRange(p, p + length.toInt()))
                p += length.toInt()
            }
            return TransportParameters(entries)
        }
    }
}

/** The TLS extensions of a message as (type, data) in order. */
typealias TlsExtensions = List<Pair<Int, ByteArray>>

/** The EncryptedExtensions (RFC 8446 §4.3.1) a server's Handshake crypto stream begins with. */
object EncryptedExtensions {
    private const val ENCRYPTED_EXTENSIONS = 8

    /** [stream] with the extensions of its first message, EncryptedExtensions, as [edit] returns them; the messages after it stay. */
    fun withExtensions(
        stream: ByteArray,
        edit: (TlsExtensions) -> TlsExtensions,
    ): ByteArray {
        check(stream[0].toInt() == ENCRYPTED_EXTENSIONS) { "not EncryptedExtensions: handshake type ${stream[0]}" }
        val declared = ((stream[1].toInt() and 0xff) shl 16) or ((stream[2].toInt() and 0xff) shl 8) or (stream[3].toInt() and 0xff)
        val end = 4 + declared
        check(end <= stream.size) { "EncryptedExtensions declares $declared bytes and ${stream.size - 4} follow its header" }
        val parsed = mutableListOf<Pair<Int, ByteArray>>()
        var p = 6
        while (p < end) {
            val length = ((stream[p + 2].toInt() and 0xff) shl 8) or (stream[p + 3].toInt() and 0xff)
            parsed +=
                (((stream[p].toInt() and 0xff) shl 8) or (stream[p + 1].toInt() and 0xff)) to stream.copyOfRange(p + 4, p + 4 + length)
            p += 4 + length
        }
        val extensions =
            edit(parsed).fold(ByteArray(0)) { acc, (type, data) ->
                acc + byteArrayOf((type shr 8).toByte(), type.toByte(), (data.size shr 8).toByte(), data.size.toByte()) + data
            }
        val body = byteArrayOf((extensions.size shr 8).toByte(), extensions.size.toByte()) + extensions
        return byteArrayOf(ENCRYPTED_EXTENSIONS.toByte(), (body.size shr 16).toByte(), (body.size shr 8).toByte(), body.size.toByte()) +
            body + stream.copyOfRange(end, stream.size)
    }
}

/** A TLS 1.3 ClientHello (RFC 8446 §4.1.2) whose `quic_transport_parameters` extension (RFC 9001 §8.2) can be read and replaced. */
object ClientHello {
    private const val CLIENT_HELLO = 1
    private const val QUIC_TRANSPORT_PARAMETERS = 0x39

    /** The transport parameters [hello] carries. */
    fun transportParameters(hello: ByteArray): TransportParameters {
        val layout = layout(hello)
        return TransportParameters.parse(hello.copyOfRange(layout.dataStart, layout.dataEnd))
    }

    /** [hello] with its transport parameters replaced by [parameters], every length on the way renewed. */
    fun withTransportParameters(
        hello: ByteArray,
        parameters: TransportParameters,
    ): ByteArray {
        val layout = layout(hello)
        val data = parameters.encode()
        val extension = u16(QUIC_TRANSPORT_PARAMETERS) + u16(data.size) + data
        val extensions =
            hello.copyOfRange(layout.extensionsStart, layout.extensionStart) + extension +
                hello.copyOfRange(layout.dataEnd, hello.size)
        val body = hello.copyOfRange(4, layout.extensionsStart - 2) + u16(extensions.size) + extensions
        return byteArrayOf(CLIENT_HELLO.toByte(), (body.size shr 16).toByte(), (body.size shr 8).toByte(), body.size.toByte()) + body
    }

    /** The TLS extension types a forged ClientHello changes (RFC 8446 §4.2, RFC 9001 §8.2, RFC 7301). */
    object ExtensionType {
        const val ALPN = 16
        const val QUIC_TRANSPORT_PARAMETERS = 0x39

        /** The extension number of the quic_transport_parameters of the drafts before RFC 9001. */
        const val QUIC_TRANSPORT_PARAMETERS_DRAFT = 0xffa5
    }

    /** [hello] with its extensions as [edit] returns them from the list of (type, data) it carries; every length on the way is renewed. */
    fun withExtensions(
        hello: ByteArray,
        edit: (TlsExtensions) -> TlsExtensions,
    ): ByteArray {
        val layout = layout(hello)
        val parsed = mutableListOf<Pair<Int, ByteArray>>()
        var p = layout.extensionsStart
        while (p < hello.size) {
            val length = readU16(hello, p + 2)
            parsed += readU16(hello, p) to hello.copyOfRange(p + 4, p + 4 + length)
            p += 4 + length
        }
        val extensions = edit(parsed).fold(ByteArray(0)) { acc, (type, data) -> acc + u16(type) + u16(data.size) + data }
        val body = hello.copyOfRange(4, layout.extensionsStart - 2) + u16(extensions.size) + extensions
        return byteArrayOf(CLIENT_HELLO.toByte(), (body.size shr 16).toByte(), (body.size shr 8).toByte(), body.size.toByte()) + body
    }

    /** The ALPN extension data (RFC 7301 §3.1) offering exactly [protocols]. */
    fun alpnOf(vararg protocols: String): ByteArray {
        val list = protocols.fold(ByteArray(0)) { acc, name -> acc + byteArrayOf(name.length.toByte()) + name.encodeToByteArray() }
        return u16(list.size) + list
    }

    private class Layout(
        val extensionsStart: Int,
        val extensionStart: Int,
        val dataStart: Int,
        val dataEnd: Int,
    )

    private fun layout(hello: ByteArray): Layout {
        check(hello[0].toInt() == CLIENT_HELLO) { "not a ClientHello: handshake type ${hello[0]}" }
        val declared = ((hello[1].toInt() and 0xff) shl 16) or ((hello[2].toInt() and 0xff) shl 8) or (hello[3].toInt() and 0xff)
        check(declared + 4 == hello.size) { "the ClientHello declares $declared bytes and ${hello.size - 4} follow its header" }
        var p = 4 + 2 + 32 // header, legacy_version, random
        p += 1 + (hello[p].toInt() and 0xff) // legacy_session_id
        p += 2 + readU16(hello, p) // cipher_suites
        p += 1 + (hello[p].toInt() and 0xff) // legacy_compression_methods
        val extensionsLength = readU16(hello, p)
        val extensionsStart = p + 2
        check(extensionsStart + extensionsLength == hello.size) { "the extensions do not end the ClientHello" }
        p = extensionsStart
        while (p < hello.size) {
            val type = readU16(hello, p)
            val length = readU16(hello, p + 2)
            if (type == QUIC_TRANSPORT_PARAMETERS) return Layout(extensionsStart, p, p + 4, p + 4 + length)
            p += 4 + length
        }
        error("the ClientHello carries no quic_transport_parameters extension")
    }

    private fun readU16(
        bytes: ByteArray,
        at: Int,
    ): Int = ((bytes[at].toInt() and 0xff) shl 8) or (bytes[at + 1].toInt() and 0xff)

    private fun u16(value: Int): ByteArray = byteArrayOf((value shr 8).toByte(), value.toByte())
}
