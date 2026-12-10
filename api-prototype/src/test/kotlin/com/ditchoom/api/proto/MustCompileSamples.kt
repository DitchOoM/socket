package com.ditchoom.api.proto

import com.ditchoom.api.proto.sample.AlertApi
import com.ditchoom.api.proto.sample.Banned
import com.ditchoom.api.proto.sample.ChatLine
import com.ditchoom.api.proto.sample.GameApi
import com.ditchoom.api.proto.sample.NewsApi
import com.ditchoom.api.proto.sample.NoSuchRoom
import com.ditchoom.api.proto.sample.PlayerMoved
import com.ditchoom.api.proto.sample.Room
import com.ditchoom.api.proto.sample.RoomError
import com.ditchoom.api.proto.sample.RoomState
import com.ditchoom.api.proto.sample.compatible
import com.ditchoom.api.proto.sample.over
import com.ditchoom.api.proto.sample.realtime
import com.ditchoom.api.proto.sample.server

// Every function here is a combination the capability model must ACCEPT. None of them runs: the compiler is the
// test. The combinations that must NOT compile live in must-not-compile/, and MustNotCompileTest compiles those.

/** An origin with a datagram lane takes the API as it is typed. */
private fun realtimeOverHttp3(origin: Http3Origin): GameApi = GameApi.realtime(origin)

/** An origin without one takes it through the messages' falls-back-to delivery. */
private fun compatibleOverHttp1(origin: Http1Origin): GameApi = GameApi.compatible(origin)

/** An answer is exhaustive without an else: value, refusal, or a call that failed. */
private fun describe(answer: Answer<Room, RoomError>): String =
    when (answer) {
        is Answer.Ok -> "room ${answer.value.name}"
        is Answer.Refused ->
            when (answer.error) {
                NoSuchRoom -> "no such room"
                Banned -> "banned"
            }
        is Answer.Failed -> "failed ${answer.failure}"
    }

/** A cursor lane carries only moves, so a newest-wins buffer fits it. */
private suspend fun cursorWithLatestWins(api: GameApi) {
    api.cursor("r", SendBuffer.LatestWins) {
        send(PlayerMoved(1, 2))
        receiveEach { }
    }
}

/** A live lane carries everything, so a rendezvous or a bounded buffer fits it. */
private suspend fun liveWithBoundedBuffer(api: GameApi) {
    api.live("r", SendBuffer.Bounded(65_536)) {
        send(ChatLine("hello"))
        finish()
    }
}

/** Inside a read the lane is a run of bytes: no send, only the room that is left. */
private suspend fun readInsideLive(api: GameApi) {
    api.live("r") {
        val left: Int = read { remaining() }
        send(ChatLine("more, $left bytes of room"))
    }
}

/** A server takes an offer, accepts it with a lane, and refuses the ones it does not want. */
private fun serverOverHttp3(origin: Http3Origin) {
    GameApi.server(origin, { _: String -> Answer.Failed(CallFailure.NotConnected) }) { _, offer ->
        offer.accept {
            send(RoomState(1))
            finish()
        }
        offer.reject(403)
    }
}

/** An origin that carries and redelivers takes the alert API without answering any request. */
private fun alertsOverMqtt(origin: MqttOrigin): AlertApi = AlertApi.over(origin)

/** A resumed lane reconnects with the default backoff. */
private suspend fun newsWithDefaultReconnect(api: NewsApi) {
    val seen = mutableListOf<String>()
    api.headlines {
        receiveEach { seen.add(it.title) }
    }
}

/** A resumed lane can also ask what to do after each end. */
private suspend fun newsWithDecidedReconnect(api: NewsApi) {
    api.headlines(Reconnect.Decide { ReconnectDecision.Stop }) {
        receiveEach { }
    }
}
