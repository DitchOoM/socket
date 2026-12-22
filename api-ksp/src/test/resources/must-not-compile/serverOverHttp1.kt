package case

import com.ditchoom.api.proto.Answer
import com.ditchoom.api.proto.CallFailure
import com.ditchoom.api.proto.Http1Origin
import com.ditchoom.api.proto.Http3Origin
import com.ditchoom.api.proto.sample.GameApi
import com.ditchoom.api.proto.sample.Room
import com.ditchoom.api.proto.sample.RoomError
import com.ditchoom.api.proto.sample.server

private val noRoom: suspend (String) -> Answer<Room, RoomError> = { _: String -> Answer.Failed(CallFailure.NotConnected) }

// The server's live lane carries moves that travel as datagrams, and an HTTP/1 origin has no datagram lane.
fun serverOverHttp1(): Unit = GameApi.server(Http1Origin("h"), noRoom) { _, _ -> } // BREAK
// FIX: fun serverOverHttp1(): Unit = GameApi.server(Http3Origin("h"), noRoom) { _, _ -> }