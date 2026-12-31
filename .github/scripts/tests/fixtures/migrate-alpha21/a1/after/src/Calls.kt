package app

import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.orReturn

/**
 * A call answers [Outcome]. In prose, Outcome<String> stays as it is.
 *
 * ```kotlin
 * suspend fun sample(): Outcome<Unit, Failure> = Outcome.Ok
 * ```
 *
 * ```kotlin given="serve: suspend (Int) -> Outcome<Unit, Failure>"
 * serve(1)
 * ```
 *
 * ```kotlin skip="a proposal"
 * suspend fun later(): Outcome<Unit> = Outcome.Ok
 * ```
 */
suspend fun plain(): Outcome<String, Failure> = Outcome.ok("a")

suspend fun nested(): Outcome<Outcome<Int, Failure>, Failure> = Outcome.ok(Outcome.ok(1))

suspend fun pair(): Outcome<Pair<Int, String>, Failure> = Outcome.ok(1 to "a")

suspend fun lambda(block: suspend (Int, String) -> Outcome<Map<String, List<Int>>, Failure>): Outcome<() -> Int, Failure> = TODO()

suspend fun qualified(): com.ditchoom.outcome.Outcome<Unit, Failure> = Outcome.Ok

fun anything(o: Outcome<*, *>): Boolean = o is Outcome<*, *>

val twoAlready: Outcome<Int, com.ditchoom.outcome.Failure> = TODO()

val text = "a string with Outcome<Int> in it"

// a comment with Outcome<Int> in it
val foreign: ParseOutcome<Int> = TODO()
val dotted: other.Outcome<Int> = TODO()
