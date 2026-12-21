package fp.app

import com.ditchoom.http.Authority
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.h3.*
import com.ditchoom.http.h3.client.*
import com.ditchoom.http.h3.server.*
import com.ditchoom.http.h3.webtransport.*
import com.ditchoom.quic.quiche.Quiche
import kotlinx.coroutines.*

@OptIn(ExperimentalHttpApi::class)
fun probe(n: Int, s: String): String {
    CoroutineScope(Dispatchers.Default).launch {
        connectHttp3(Quiche, Origin.Https(s, n)) {
            val r = request(Http3Request(method = Method.Get, authority = Authority(s), path = RequestTarget("/")))
            r.close()
        }
    }
    return s
}
