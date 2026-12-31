package app

import com.ditchoom.outcome.LengthMismatch
import com.ditchoom.outcome.Failure

fun declared(f: Failure): Long? = if (f is LengthMismatch) f.declared else null
