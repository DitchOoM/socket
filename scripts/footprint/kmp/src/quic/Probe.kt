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
        connectQuic(s, n, QuicOptions(applicationProtocols = listOf(ApplicationProtocol.H3))) { c ->
            c.openStream { st -> st.toString() }
        }
    }
    return s
}
