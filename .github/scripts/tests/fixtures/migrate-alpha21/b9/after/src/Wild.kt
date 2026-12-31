package app

import com.ditchoom.io.*
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.NotDecoded

fun rejected(f: Failure) = f is NotDecoded
