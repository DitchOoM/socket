package app

import com.ditchoom.http.LengthMismatch
import com.ditchoom.outcome.Failure

fun declared(f: Failure): Long? = if (f is LengthMismatch) f.declared else null
