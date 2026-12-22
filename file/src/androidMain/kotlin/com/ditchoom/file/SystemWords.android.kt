package com.ditchoom.file

/** Android's C library has English words only. */
internal actual object SystemWords {
    actual fun of(code: Int): String = ""
}
