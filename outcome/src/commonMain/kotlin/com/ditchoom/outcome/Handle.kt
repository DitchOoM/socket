package com.ditchoom.outcome

/**
 * Marks a public variant of a sealed type as a handle: something a caller holds and closes (a stream, a connection, the stream an
 * early arrival carries), whose identity is the object and not its fields. `CoreDefaultsCheck` rule K asks every other variant for
 * value equality (`data object`, `value class` or [Value]); a handle keeps the identity equality of any class and is exempt.
 *
 * A marker only the build reads: source retention, nothing of it reaches the bytecode.
 */
@Retention(AnnotationRetention.SOURCE)
@Target(AnnotationTarget.CLASS)
public annotation class Handle
