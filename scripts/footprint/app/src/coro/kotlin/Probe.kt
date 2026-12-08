package fp.app
import kotlinx.coroutines.*
fun probe(n: Int, s: String): String { CoroutineScope(Dispatchers.Default).launch { delay(n.toLong()) }; return s }
