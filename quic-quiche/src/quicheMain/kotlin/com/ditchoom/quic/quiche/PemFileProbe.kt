package com.ditchoom.quic.quiche

/** What the file at a path is, as far as a server's identity cares: there, readable, and carrying PEM armour. */
internal sealed interface PemFile {
    /** Nothing is at the path. */
    data object NotFound : PemFile

    /** Something is at the path and it cannot be read: permissions, a directory, an I/O error. */
    data object Unreadable : PemFile

    /** The file reads and its first bytes hold a PEM `-----BEGIN ` line. */
    data object Armoured : PemFile

    /** The file reads and its first bytes hold no PEM `-----BEGIN ` line. */
    data object Plain : PemFile
}

/** Reads the head of the file at [path] (never all of it) and says what it is. */
internal expect fun pemFileAt(path: String): PemFile

/** How much of a file's head [pemFileAt] looks at for the armour line. */
internal const val PEM_HEAD_BYTES = 8192

internal const val PEM_ARMOUR = "-----BEGIN "
