package com.ditchoom.api.proto.sample

import com.ditchoom.api.proto.Answer
import com.ditchoom.api.proto.CallFailure
import com.ditchoom.api.proto.ChannelOffer
import com.ditchoom.api.proto.DatagramLane
import com.ditchoom.api.proto.Duplex
import com.ditchoom.api.proto.HttpExchange
import com.ditchoom.api.proto.SendBuffer
import com.ditchoom.api.proto.StreamLanes

/** What a generator writes for [GameApi] on an origin that carries every message as it is typed. */
fun <C> GameApi.Companion.realtime(origin: C): GameApi
    where C : HttpExchange, C : StreamLanes, C : DatagramLane = GameStandIn

/**
 * What a generator writes for [GameApi] on an origin without a datagram lane: every [GameIn] that is not a
 * [com.ditchoom.api.proto.Datagram] is [com.ditchoom.api.proto.FallsBackTo] an ordered delivery, so the API still
 * fits an origin that only carries ordered lanes.
 */
fun <C> GameApi.Companion.compatible(origin: C): GameApi
    where C : HttpExchange, C : StreamLanes = GameStandIn

/** The server half of [GameApi], for an origin that carries every message as it is typed. */
fun <C> GameApi.Companion.server(
    origin: C,
    room: suspend (String) -> Answer<Room, RoomError>,
    live: suspend (String, ChannelOffer<GameIn, GameOut>) -> Unit,
): Unit where C : HttpExchange, C : StreamLanes, C : DatagramLane = Unit

/** The stand-in: every answer is a failure, and no lane ever opens. */
private object GameStandIn : GameApi {
    override suspend fun room(id: String): Answer<Room, RoomError> = Answer.Failed(CallFailure.NotConnected)

    override suspend fun <R> live(
        id: String,
        buffer: SendBuffer<GameIn>,
        block: suspend Duplex<GameIn, GameOut>.() -> R,
    ): R = noLaneToRun()

    override suspend fun <R> cursor(
        id: String,
        buffer: SendBuffer<PlayerMoved>,
        block: suspend Duplex<PlayerMoved, GameOut>.() -> R,
    ): R = noLaneToRun()
}
