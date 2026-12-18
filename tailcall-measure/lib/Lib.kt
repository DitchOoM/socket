package lib

/** Stands for our published library: compiled with our flag (wrap off). Shapes copy TcpFrameHandler / TcpReply. */
class Tick(@JvmField var id: Int, @JvmField var payload: Int)

interface Reply {
    suspend fun send(value: Tick)
}

fun interface Handler {
    suspend fun onFrame(value: Tick, reply: Reply)
}
