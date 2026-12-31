package app

import com.ditchoom.io.*
import com.ditchoom.outcome.Failure

fun rejected(f: Failure) = f is DecodeRejected
