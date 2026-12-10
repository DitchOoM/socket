package case

import com.ditchoom.api.proto.Answer
import com.ditchoom.api.proto.sample.GameApi
import com.ditchoom.api.proto.sample.Room
import com.ditchoom.api.proto.sample.RoomError

// An answer is a value, a refusal or a failed call: a when over one is exhaustive or it does not compile.
suspend fun nonExhaustiveAnswer(api: GameApi): String {
    val answer: Answer<Room, RoomError> = api.room("r")
    return when (answer) { is Answer.Ok -> "room"; is Answer.Refused -> "refused" } // BREAK
    // FIX:     return when (answer) { is Answer.Ok -> "room"; is Answer.Refused -> "refused"; is Answer.Failed -> "failed" }
}