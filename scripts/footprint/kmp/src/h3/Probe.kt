package fp.app
import com.ditchoom.socket.http3.*
import com.ditchoom.socket.http3.codec.*
import kotlinx.coroutines.*
fun probe(n: Int, s: String): String {
    CoroutineScope(Dispatchers.Default).launch {
        withHttp3Connection(s, n) {
            val r = request(Http3Request(method = "GET", authority = s, path = "/"))
            r.close()
        }
    }
    return s
}
