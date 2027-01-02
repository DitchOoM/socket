package org.example.app

/** The app's own type of the same name: nothing of the library's, so nothing moves and no import is added. */
class LengthMismatch(
    val wanted: Int,
)

fun tooShort(): LengthMismatch = LengthMismatch(wanted = 4)
