package com.ditchoom.file

/**
 * Before JDK 21 there is no way to ask, so an error told in another language than English stays [FileFailure.PlatformSaid]. From 21 on the class of
 * the same name under `META-INF/versions/21` (`src/jvm21Main`) takes the place of this one.
 */
internal actual object SystemWords {
    actual fun of(code: Int): String = ""
}
