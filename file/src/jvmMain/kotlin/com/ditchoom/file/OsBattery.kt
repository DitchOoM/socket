package com.ditchoom.file

/**
 * The battery of a Mac or a Windows machine. A JVM reaches it only through a foreign call, which JDK 21 has: there the class of the same name under
 * `META-INF/versions/21` (`src/jvm21Main`) takes the place of this one, which does not know.
 */
internal object OsBattery {
    /** What the battery holds in percent; -1 when there is none, -2 when nobody can say. */
    fun percent(): Int = -2
}
