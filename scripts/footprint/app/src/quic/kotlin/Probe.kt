package fp.app

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.quic.*
import com.ditchoom.socket.quic.session.*
import com.ditchoom.socket.quic.trust.*
import com.ditchoom.socket.quic.tuning.*
import com.ditchoom.socket.testsuite.quic.*
import kotlinx.coroutines.*

fun probe(n: Int, s: String): String {
    CoroutineScope(Dispatchers.Default).launch {
        QuicConnection.connect(s, n, Alpn(ApplicationProtocol.H3), QuicOptions.Default) {
            openStream { st -> st.toString() }
        }
    }
    return s
}
