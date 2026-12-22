package com.ditchoom.api.proto.sample

import com.ditchoom.api.proto.Answer
import com.ditchoom.api.proto.Channel
import com.ditchoom.api.proto.Duplex
import com.ditchoom.api.proto.GET
import com.ditchoom.api.proto.Path
import com.ditchoom.api.proto.SendBuffer

/** The room API: what a generator writes for an origin that can carry all of it. */
interface GameApi {
    /** The room [id]. */
    @GET("/rooms/{id}")
    suspend fun room(
        @Path("id") id: String,
    ): Answer<Room, RoomError>

    /** A lane carrying every [GameIn] into the room [id], buffered as [buffer] says. */
    @Channel("/rooms/{id}/live")
    suspend fun <R> live(
        @Path("id") id: String,
        buffer: SendBuffer<GameIn> = SendBuffer.Rendezvous,
        block: suspend Duplex<GameIn, GameOut>.() -> R,
    ): R

    /** A lane carrying only moves into the room [id], newest-first as [buffer] says. */
    @Channel("/rooms/{id}/cursor")
    suspend fun <R> cursor(
        @Path("id") id: String,
        buffer: SendBuffer<PlayerMoved> = SendBuffer.LatestWins,
        block: suspend Duplex<PlayerMoved, GameOut>.() -> R,
    ): R

    /** Where the generated factories of this API hang. */
    companion object
}
