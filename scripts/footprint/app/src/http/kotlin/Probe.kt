@file:OptIn(com.ditchoom.http.ExperimentalHttpApi::class)

package fp.app

import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.get
import com.ditchoom.http.client.httpClient
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Shutdown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

// One GET of "/" as an app makes it: the HTTP client a consumer links, HTTP/1.1 and HTTP/2 with it.
fun probe(n: Int, s: String): String {
    CoroutineScope(Dispatchers.Default).launch {
        val http = ConnectionScope(CoroutineScope(SupervisorJob())).httpClient()
        http.get("http://$s:$n/", Bodies.Text)
        http.shutdown(Shutdown.Immediate)
    }
    return s
}
