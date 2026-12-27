package docsamples

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder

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

fun spkiOf(der: ReadBuffer): String = ""

interface Signalling {
    suspend fun publish(hash: com.ditchoom.transport.tls.CertificateHash)
}
