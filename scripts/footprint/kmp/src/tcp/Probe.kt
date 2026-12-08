package fp.app

import com.ditchoom.buffer.*
import com.ditchoom.network.*
import com.ditchoom.socket.*
import kotlinx.coroutines.*

fun probe(n: Int, s: String): String {
    CoroutineScope(Dispatchers.Default).launch {
        ClientSocket.connect(n, s) { sock ->
            val b = BufferFactory.Default.allocate(64)
            b.writeInt(n); b.resetForRead()
            sock.write(b)
            sock.read()
        }
    }
    return s
}
