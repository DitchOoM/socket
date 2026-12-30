package fp.app

import com.ditchoom.address.Dial
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

fun probe(
    n: Int,
    s: String,
): String {
    CoroutineScope(Dispatchers.Default).launch {
        connectQuic(Quiche, Dial(s, n), Alpn(ApplicationProtocol("h3")), QuicClientOptions.Default) {
            openStream { toString() }
        }
    }
    return s
}
