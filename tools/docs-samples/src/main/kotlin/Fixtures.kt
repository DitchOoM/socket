package docsamples

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Codec
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize

// Names the guide's samples use without defining: a value of the reader's own, or one of their functions.

fun process(buffer: ReadBuffer) {}

fun process(text: String) {}

class Ping(
    val sequence: Int,
)

object PingEncoder : Encoder<Ping> {
    override fun encode(
        buffer: WriteBuffer,
        value: Ping,
        context: EncodeContext,
    ) {
        buffer.writeInt(value.sequence)
    }
}

object PingCodec : Codec<Ping> {
    override val wireSize: WireSize = WireSize.exact(4.bytes)

    override fun encode(
        buffer: WriteBuffer,
        value: Ping,
        context: EncodeContext,
    ) {
        buffer.writeInt(value.sequence)
    }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): Ping = Ping(buffer.readInt())
}

fun spkiOf(der: ReadBuffer): String = ""

interface Signalling {
    suspend fun publish(hash: com.ditchoom.transport.tls.CertificateHash)
}

/** The close codes of the chat app the close samples are written for. */
enum class ChatClose(
    override val code: Long,
) : com.ditchoom.outcome.CloseCode {
    UserLeft(1),
    TooManyMessages(2),
}

fun react(code: ChatClose) {}

fun log(wire: Long) {}

fun reconnect() {}

fun forget() {}

fun slowDown() {}
