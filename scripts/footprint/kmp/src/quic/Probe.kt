package fp.app

import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.openStream
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.*
import com.ditchoom.quic.quiche.*
import com.ditchoom.quic.session.*
import com.ditchoom.quic.trust.*
import com.ditchoom.quic.tuning.*
import com.ditchoom.testsuite.quic.*
import com.ditchoom.transport.ApplicationProtocol
import kotlinx.coroutines.*

fun probe(n: Int, s: String): String {
    CoroutineScope(Dispatchers.Default).launch {
        connectQuic(Quiche, s, n, Alpn(ApplicationProtocol.Http3), QuicOptions.Default) {
            openStream { toString() }
        }
    }
    return s
}
