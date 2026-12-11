package fp.app

import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.http.h3.*
import com.ditchoom.http.h3.client.*
import com.ditchoom.http.h3.server.*
import com.ditchoom.http.h3.webtransport.*
import kotlinx.coroutines.*

fun probe(n: Int, s: String): String {
    CoroutineScope(Dispatchers.Default).launch {
        withHttp3Connection(Quiche, s, n) {
            val r = request(Http3Request(method = "GET", authority = s, path = "/"))
            r.close()
        }
    }
    return s
}
