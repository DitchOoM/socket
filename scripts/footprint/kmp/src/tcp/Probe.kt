package fp.app

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.io.read
import com.ditchoom.io.write
import com.ditchoom.tcp.ClientTls
import com.ditchoom.tcp.connectTcp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.ditchoom.address.Dial

fun probe(n: Int, s: String): String {
    CoroutineScope(Dispatchers.Default).launch {
        connectTcp(Dial(s, n), ClientTls.Plaintext) {
            val b = BufferFactory.Default.allocate(64.bytes)
            b.writeInt(n)
            b.resetForRead()
            write(b)
            read { skip() }
        }
    }
    return s
}
