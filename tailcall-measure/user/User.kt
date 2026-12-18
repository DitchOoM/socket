package user

import lib.Handler
import lib.Reply
import lib.Tick

/** What a consumer writes. Compiled with Kotlin 2.5's DEFAULT language features (or with the flag, per case). */
class ClassHandler : Handler {
    override suspend fun onFrame(value: Tick, reply: Reply) {
        reply.send(value) // last line: a tail call
    }
}

class HelperHandler : Handler {
    private suspend fun answer(t: Tick, reply: Reply) {
        t.payload = t.payload + 1000
        reply.send(t)
    }

    override suspend fun onFrame(value: Tick, reply: Reply) = answer(value, reply)
}

object Handlers {
    @JvmStatic
    fun lambda(): Handler = Handler { value, reply -> reply.send(value) }
}
