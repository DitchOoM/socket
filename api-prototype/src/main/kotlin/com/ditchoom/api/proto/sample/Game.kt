package com.ditchoom.api.proto.sample

import com.ditchoom.api.proto.Datagram
import com.ditchoom.api.proto.FallsBackTo
import com.ditchoom.api.proto.MaxBytes
import com.ditchoom.api.proto.Ordered
import com.ditchoom.api.proto.Status

/** What a peer sends into a room. */
sealed interface GameIn

/** A player's move: small enough for a datagram, and ordered where the carrier has none. */
data class PlayerMoved(
    @MaxBytes(64) val x: Int,
    val y: Int,
) : GameIn,
    Datagram,
    FallsBackTo<Ordered>

/** A line of chat, which only rides a lane that keeps its order. */
data class ChatLine(
    val text: String,
) : GameIn,
    Ordered

/** What a room sends back. */
sealed interface GameOut

/** The players in the room after the last move. */
data class RoomState(
    val players: Int,
) : GameOut,
    Ordered

/** A room a peer may join. */
data class Room(
    val name: String,
)

/** Why a room could not be answered for. */
sealed interface RoomError

/** The room does not exist. */
@Status(404)
data object NoSuchRoom : RoomError

/** The peer is not allowed into the room. */
@Status(403)
data object Banned : RoomError
