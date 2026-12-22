package case

import com.ditchoom.api.proto.sample.ChatLine
import com.ditchoom.api.proto.sample.GameApi

// Inside a read the lane is a run of bytes: a send belongs to the lane, not to the read.
suspend fun sendInsideRead(api: GameApi) {
    api.live("r") {
        read { send(ChatLine("x")) } // BREAK
        // FIX:         read { remaining() }
    }
}