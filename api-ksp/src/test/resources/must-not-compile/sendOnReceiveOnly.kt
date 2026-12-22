package case

import com.ditchoom.api.proto.sample.Headline
import com.ditchoom.api.proto.sample.NewsApi

// A news lane only receives: it has no send to call.
suspend fun sendOnReceiveOnly(api: NewsApi) {
    api.headlines { send(Headline("x")) } // BREAK
    // FIX:     api.headlines { receiveEach { } }
}