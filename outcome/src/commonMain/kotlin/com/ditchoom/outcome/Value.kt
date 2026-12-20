package com.ditchoom.outcome

/**
 * Marks a final class as a value: the Poko compiler plugin (applied to every module by `com.ditchoom.conventions`) generates
 * `equals`, `hashCode` and `toString` over every primary-constructor property, and nothing else. There is no `copy` and no
 * `componentN`, so a field added later never changes a compiled caller's signature: growth is a secondary constructor that keeps
 * the old one.
 *
 * Used for the public cases of a sealed family that carry fields (a `data class` would publish `copy` and `componentN`; both
 * change when a field is added, and `componentN` reorders silently). A case without fields stays a `data object`; a case with one
 * field may be a `value class`.
 *
 * Source retention: nothing of this annotation reaches the bytecode, so no artifact is added to a consumer's classpath.
 */
@Retention(AnnotationRetention.SOURCE)
@Target(AnnotationTarget.CLASS)
public annotation class Value
