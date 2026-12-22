package case

import com.ditchoom.api.proto.SendBuffer
import com.ditchoom.api.proto.sample.GameApi

// A live lane carries chat, which is ordered and not a datagram, so a newest-wins buffer does not fit it.
suspend fun latestWinsOnMixedChannel(api: GameApi) {
    api.live("r", SendBuffer.LatestWins) { } // BREAK
    // FIX:     api.live("r", SendBuffer.Rendezvous) { }
}