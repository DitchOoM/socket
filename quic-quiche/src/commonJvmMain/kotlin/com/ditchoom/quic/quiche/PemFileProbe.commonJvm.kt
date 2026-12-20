package com.ditchoom.quic.quiche

import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Paths

internal actual fun pemFileAt(path: String): PemFile =
    try {
        Files.newInputStream(Paths.get(path)).use { input ->
            @Suppress("NoByteArrayInProd") // java.io.InputStream.read has no buffer-typed overload
            val head = ByteArray(PEM_HEAD_BYTES)
            val read = input.read(head)
            if (read > 0 && String(head, 0, read, Charsets.ISO_8859_1).contains(PEM_ARMOUR)) PemFile.Armoured else PemFile.Plain
        }
    } catch (gone: NoSuchFileException) {
        PemFile.NotFound
    } catch (denied: IOException) {
        PemFile.Unreadable
    }
