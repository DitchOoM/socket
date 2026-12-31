package app

import com.ditchoom.io.DecodeRejected
import com.ditchoom.io.PartAlreadyRead
import com.ditchoom.io.ReceiveStream
import com.ditchoom.outcome.Failure
import com.ditchoom.tcp.HalfCloseNotOnTheWire

fun why(failure: Failure): String =
    when (failure) {
        is DecodeRejected -> failure.thrown.toString()
        PartAlreadyRead -> "part of it was read"
        HalfCloseNotOnTheWire -> "no half close under TLS"
        else -> "other"
    }

// A comment about DecodeRejected stays as it is.
val text = "DecodeRejected in a string stays"
val qualified: Any = com.ditchoom.io.PartAlreadyRead
