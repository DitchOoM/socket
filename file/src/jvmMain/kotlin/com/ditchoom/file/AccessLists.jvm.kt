package com.ditchoom.file

/**
 * Before JDK 21 there is no way to ask, so an access list on the old file is neither seen nor copied. From 21 on the class of the same name
 * under `META-INF/versions/21` (`src/jvm21Main`) takes the place of this one.
 */
internal actual object AccessLists {
    actual fun of(from: String): Int = NONE

    actual fun give(
        from: String,
        to: String,
    ): Boolean = false
}
