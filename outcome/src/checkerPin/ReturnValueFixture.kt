@file:MustUseReturnValues

// Compiled by :outcome:pinReturnValueChecker (not part of any source set). Pins what Kotlin's return-value checker flags
// when a call's result is ignored. The expected set is in the task; a Kotlin bump that changes it fails the build.
import kotlin.jvm.JvmInline

@JvmInline
value class Held<out R>(
    val held: Any?,
)

fun valueClassReturn(): Held<Unit> = Held(Unit)

suspend fun suspendValueClassReturn(): Held<Unit> = Held(Unit)

fun interface Verb {
    suspend fun run(): Held<Unit>
}

@IgnorableReturnValue
fun ignorableValueClassReturn(): Held<Unit> = Held(Unit)

fun unitReturn() = Unit

fun consume(held: Held<Unit>) = Unit

suspend fun callers(verb: Verb) {
    valueClassReturn()
    suspendValueClassReturn()
    verb.run()
    ignorableValueClassReturn()
    unitReturn()
    val kept = valueClassReturn()
    consume(kept)
}
