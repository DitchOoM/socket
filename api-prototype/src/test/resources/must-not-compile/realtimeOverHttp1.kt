package case

import com.ditchoom.api.proto.Http1Origin
import com.ditchoom.api.proto.sample.GameApi
import com.ditchoom.api.proto.sample.compatible
import com.ditchoom.api.proto.sample.realtime

// A live lane's moves travel as datagrams, and an HTTP/1 origin has no datagram lane.
fun realtimeOverHttp1(): GameApi = GameApi.realtime(Http1Origin("h")) // BREAK
// FIX: fun realtimeOverHttp1(): GameApi = GameApi.compatible(Http1Origin("h"))