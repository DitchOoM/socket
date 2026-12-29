package com.ditchoom.http.h3.tunnel

import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.IpParse
import com.ditchoom.address.Port
import com.ditchoom.address.PortParse
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.codec.annotations.DispatchOn
import com.ditchoom.buffer.codec.annotations.DispatchValue
import com.ditchoom.buffer.codec.annotations.FramedBy
import com.ditchoom.buffer.codec.annotations.PacketType
import com.ditchoom.buffer.codec.annotations.ProtocolMessage
import com.ditchoom.buffer.codec.annotations.UseCodec
import com.ditchoom.http.h3.Http3FrameType
import com.ditchoom.http.h3.Http3LengthCodec
import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.http.h3.VarIntCodec
import com.ditchoom.http.h3.webtransport.AvailableProtocols
import com.ditchoom.http.h3.webtransport.WebTransportSubprotocols
import com.ditchoom.outcome.Value
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.QuicVarInt
import com.ditchoom.quic.SizedEncoder
import kotlin.jvm.JvmInline

// The wire of a relay, "Proxying Bound UDP in HTTP", draft-ietf-masque-connect-udp-listen-16: three capsules that give a Context ID its
// meaning, the address in front of a payload whose Context ID has none, and two header fields.

/** The draft's field of both messages (section 6): this end can do it. */
internal const val CONNECT_UDP_BIND = "connect-udp-bind"
internal const val CONNECT_UDP_BIND_ON = "?1"

/** Where the proxy receives for the client (section 7). */
internal const val PROXY_PUBLIC_ADDRESS = "proxy-public-address"

/** The capsule types 0x11 to 0x13, as a varint. */
@JvmInline
@ProtocolMessage
internal value class RelayCapsuleType(
    @UseCodec(VarIntCodec::class) val raw: Long,
) {
    @DispatchValue
    val type: Int get() = if (raw in 0..Int.MAX_VALUE.toLong()) raw.toInt() else -1

    companion object {
        const val ASSIGN = 0x11L
        const val ACK = 0x12L
        const val CLOSE = 0x13L

        fun isOne(type: Long): Boolean = type in ASSIGN..CLOSE
    }
}

/** A capsule of the draft's section 3: type, length, and a Context ID the sender of an [Assign] allocated. */
@ProtocolMessage
@DispatchOn(RelayCapsuleType::class)
@FramedBy(Http3LengthCodec::class, after = "type")
internal sealed interface RelayCapsule {
    /** The Context ID. */
    val id: Long

    /** COMPRESSION_ASSIGN: from now on [id] means [meaning]. */
    @PacketType(value = 0x11)
    @ProtocolMessage
    data class Assign(
        val type: RelayCapsuleType = RelayCapsuleType(RelayCapsuleType.ASSIGN),
        @UseCodec(VarIntCodec::class) override val id: Long,
        @UseCodec(ContextMeaningCodec::class) val meaning: ContextMeaning,
    ) : RelayCapsule

    /** COMPRESSION_ACK: the receiver of the [Assign] of [id] keeps it. */
    @PacketType(value = 0x12)
    @ProtocolMessage
    data class Ack(
        val type: RelayCapsuleType = RelayCapsuleType(RelayCapsuleType.ACK),
        @UseCodec(VarIntCodec::class) override val id: Long,
    ) : RelayCapsule

    /** COMPRESSION_CLOSE: [id] is refused, or over. */
    @PacketType(value = 0x13)
    @ProtocolMessage
    data class Close(
        val type: RelayCapsuleType = RelayCapsuleType(RelayCapsuleType.CLOSE),
        @UseCodec(VarIntCodec::class) override val id: Long,
    ) : RelayCapsule

    companion object {
        /** The longest value of one: a Context ID of eight octets and an IPv6 address. */
        const val LONGEST = 8 + 1 + 16 + 2
    }
}

/** What a Context ID stands for. */
internal sealed interface ContextMeaning {
    /** Every datagram names its peer itself (section 4). */
    data object EachNamesIts : ContextMeaning

    /** All of them are [peer]'s (section 5). */
    @Value
    class One(
        val peer: SocketAddress,
    ) : ContextMeaning
}

/** The end of an [RelayCapsule.Assign]: IP version 0, or 4 or 6 with an address and a port. */
internal object ContextMeaningCodec : Codec<ContextMeaning> {
    override val wireSize: WireSize = WireSize.between(1.bytes, AddressForm.V6.octets.bytes)

    override fun wireSize(
        value: ContextMeaning,
        context: EncodeContext,
    ): WireSize =
        WireSize.exact(
            when (value) {
                ContextMeaning.EachNamesIts -> 1.bytes
                is ContextMeaning.One -> AddressForm.of(value.peer.ip).octets.bytes
            },
        )

    override fun encode(
        buffer: WriteBuffer,
        value: ContextMeaning,
        context: EncodeContext,
    ) = when (value) {
        ContextMeaning.EachNamesIts -> buffer.writeByte(0).let { }
        is ContextMeaning.One -> writeAddress(buffer, value.peer)
    }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): ContextMeaning {
        val at = buffer.position()
        if (buffer.remaining() >= 1 && buffer[at].toInt() == 0) {
            buffer.position(at + 1)
            return ContextMeaning.EachNamesIts
        }
        val form = AddressForm.at(buffer)
        val port = if (form == AddressForm.None) 0 else form.port(buffer, at)
        if (port == 0) throw DecodeException("RelayCapsule.meaning", at, "an IP version, an address and a port", "none of them")
        buffer.position(at + form.octets)
        return ContextMeaning.One(form.address(buffer, at))
    }
}

/** How an address and a port stand on the wire, behind the octet that says the IP version. */
internal enum class AddressForm(
    val version: Int,
    val octets: Int,
) {
    /** No address: another version, or cut short. */
    None(0, 0),
    V4(4, 1 + 4 + 2),
    V6(6, 1 + 16 + 2),
    ;

    /** The upper half of the address that stands at [at], as an IPv6 address: IPv4 is `::ffff:a.b.c.d`, so each address has one form. */
    fun hi(
        buffer: ReadBuffer,
        at: Int,
    ): Long = if (this == V6) number(buffer, at + 1, 8) else 0L

    fun lo(
        buffer: ReadBuffer,
        at: Int,
    ): Long = if (this == V6) number(buffer, at + 9, 8) else MAPPED or number(buffer, at + 1, 4)

    fun port(
        buffer: ReadBuffer,
        at: Int,
    ): Int = number(buffer, at + octets - 2, 2).toInt()

    /** The address at [at] as an object, for one that is seen for the first time. Its port is not 0. */
    fun address(
        buffer: ReadBuffer,
        at: Int,
    ): SocketAddress {
        val ip = IpAddress.V6(hi(buffer, at), lo(buffer, at)).unmapped()
        return SocketAddress(ip, Port(port(buffer, at)))
    }

    companion object {
        /** The form of the address that begins at [buffer]'s position. */
        fun at(buffer: ReadBuffer): AddressForm {
            if (buffer.remaining() < 1) return None
            val form = ofVersion(buffer[buffer.position()].toInt())
            return if (buffer.remaining() < form.octets) None else form
        }

        /** The address that [at] found at [position] before, as an object. */
        fun standingAt(
            buffer: ReadBuffer,
            position: Int,
        ): SocketAddress = ofVersion(buffer[position].toInt()).address(buffer, position)

        private fun ofVersion(version: Int): AddressForm =
            when (version) {
                V4.version -> V4
                V6.version -> V6
                else -> None
            }

        fun of(ip: IpAddress): AddressForm = if (ip.unmapped().family == IpFamily.V6) V6 else V4
    }
}

/** The lower half of an IPv4 address as IPv6 writes it, before the address. */
internal const val MAPPED: Long = 0xFFFFL shl 32

/** [octets] of [buffer] from [at] as one number, the highest first, whatever the buffer's own order. */
internal fun number(
    buffer: ReadBuffer,
    at: Int,
    octets: Int,
): Long {
    var value = 0L
    // per-byte: a field of at most eight octets in network order
    for (i in at until at + octets) value = value shl 8 or (buffer[i].toLong() and 0xFF)
    return value
}

private fun writeNumber(
    buffer: WriteBuffer,
    value: Long,
    octets: Int,
) {
    // per-byte: a field of at most eight octets in network order
    for (i in octets - 1 downTo 0) buffer.writeByte((value ushr (8 * i)).toByte())
}

private fun writeAddress(
    buffer: WriteBuffer,
    peer: SocketAddress,
) {
    val form = AddressForm.of(peer.ip)
    buffer.writeByte(form.version.toByte())
    when (val ip = peer.ip.unmapped()) {
        is IpAddress.V4 -> writeNumber(buffer, ip.bits.toLong(), 4)
        is IpAddress.V6 -> {
            writeNumber(buffer, ip.hi, 8)
            writeNumber(buffer, ip.lo, 8)
        }
    }
    writeNumber(buffer, peer.port.number.toLong(), 2)
}

/** A UDP payload behind a Context ID that stands for its peer (section 5). */
internal class InContext(
    private val context: Long,
) : Encoder<ReadBuffer> {
    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) {
        QuicVarInt.write(buffer, this.context)
        Bytes.encode(buffer, value, context)
    }
}

/** A UDP payload behind the Context ID [context], which stands for nobody, and the address of [peer] (section 4). */
internal class NamingPeer(
    val context: Long,
    private val peer: SocketAddress,
) : Encoder<ReadBuffer> {
    override fun encode(
        buffer: WriteBuffer,
        value: ReadBuffer,
        context: EncodeContext,
    ) {
        QuicVarInt.write(buffer, this.context)
        writeAddress(buffer, peer)
        Bytes.encode(buffer, value, context)
    }
}

/** One capsule in a DATA frame of its own: QUIC takes all of it or nothing, so a stream never ends inside one. */
internal object CapsuleInData : SizedEncoder<RelayCapsule> {
    private fun octets(capsule: RelayCapsule): Int {
        val value =
            VarIntCodec.encodedLength(capsule.id) +
                when (capsule) {
                    is RelayCapsule.Assign ->
                        when (val meaning = capsule.meaning) {
                            ContextMeaning.EachNamesIts -> 1
                            is ContextMeaning.One -> AddressForm.of(meaning.peer.ip).octets
                        }
                    is RelayCapsule.Ack, is RelayCapsule.Close -> 0
                }
        // The type and the length are each below 64: an octet.
        return 2 + value
    }

    override fun encodedBytes(
        value: RelayCapsule,
        context: EncodeContext,
    ): Int = 2 + octets(value)

    override fun encode(
        buffer: WriteBuffer,
        value: RelayCapsule,
        context: EncodeContext,
    ) {
        QuicVarInt.write(buffer, Http3FrameType.DATA)
        QuicVarInt.write(buffer, octets(value).toLong())
        RelayCapsuleCodec.encodeInto(buffer, value, context)
    }
}

/** Whether [fields] have the bind field with the value true: once, a Boolean, its parameters ignored (section 6; RFC 9651 section 3.3.6). */
internal fun saysBind(fields: List<QpackHeaderField>): Boolean {
    val lines = fields.filter { it.name.equals(CONNECT_UDP_BIND, ignoreCase = true) }
    if (lines.size != 1) return false
    val value = lines[0].value.trim(' ')
    return value == CONNECT_UDP_BIND_ON || value.startsWith("$CONNECT_UDP_BIND_ON;")
}

/** [addresses] as the value of the public address field (section 7): a List of Strings. */
internal fun publicAddressField(addresses: List<SocketAddress>): String = addresses.joinToString(", ") { "\"$it\"" }

/** What the public address field of an answer held. */
internal sealed interface PublicAddresses {
    /** [first], and [others] behind it. */
    class Given(
        val first: SocketAddress,
        val others: List<SocketAddress>,
    ) : PublicAddresses

    /** It is missing, empty, or no list of addresses with ports. */
    data object None : PublicAddresses
}

/** The proxy's addresses in [fields]: every member is one, or the field is worth nothing. */
internal fun publicAddressesIn(fields: List<QpackHeaderField>): PublicAddresses {
    val line = fields.filter { it.name.equals(PROXY_PUBLIC_ADDRESS, ignoreCase = true) }.joinToString(", ") { it.value }
    val members =
        when (val read = WebTransportSubprotocols.parseAvailable(line)) {
            is AvailableProtocols.Offered -> read.names
            AvailableProtocols.Ignored -> return PublicAddresses.None
        }
    val addresses = ArrayList<SocketAddress>(members.size)
    for (member in members) if (!addAddress(member, addresses)) return PublicAddresses.None
    if (addresses.isEmpty()) return PublicAddresses.None
    return PublicAddresses.Given(addresses[0], addresses.drop(1))
}

private fun addAddress(
    text: String,
    to: MutableList<SocketAddress>,
): Boolean {
    val colon = text.lastIndexOf(':')
    if (colon < 1) return false
    val host = text.substring(0, colon)
    val bracketed = host.startsWith('[') && host.endsWith(']')
    val ip =
        when (val read = IpAddress.parse(if (bracketed) host.substring(1, host.length - 1) else host)) {
            is IpParse.Parsed -> read.address
            is IpParse.Invalid -> return false
        }
    // IPv6 stands in brackets, IPv4 does not (RFC 3986 section 3.2.2), and neither has a zone.
    if (bracketed != (ip.family == IpFamily.V6) || ip != ip.withoutZone()) return false
    return when (val port = Port.parse(text.substring(colon + 1))) {
        is PortParse.Parsed -> to.add(SocketAddress(ip, port.port))
        is PortParse.Invalid -> false
    }
}
