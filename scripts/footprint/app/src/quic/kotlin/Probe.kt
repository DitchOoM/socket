package fp.app
import com.ditchoom.socket.quic.*
import kotlinx.coroutines.*
fun probe(n: Int, s: String): String {
    CoroutineScope(Dispatchers.Default).launch {
        connectQuic(s, n, QuicOptions(alpnProtocols = listOf("h3"))) { c ->
            c.openStream { st -> st.toString() }
        }
    }
    return s
}
