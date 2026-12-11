package fp.app

import com.ditchoom.buffer.*
import com.ditchoom.io.*
import com.ditchoom.network.*
import com.ditchoom.tcp.*
import com.ditchoom.transport.*
import kotlinx.coroutines.*

fun probe(n: Int, s: String): String {
    CoroutineScope(Dispatchers.Default).launch {
        ClientSocket.connect(s, n) {
            val b = BufferFactory.Default.allocate(64)
            b.writeInt(n); b.resetForRead()
            write(b)
            read()
        }
    }
    return s
}
