@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.natives

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import java.nio.ByteBuffer
import java.nio.charset.Charset

/** This process's [JdkErrnoTable], built once on first use: not on a hot path. Shared by every module that reads a JDK exception. */
@InternalTcpNatApi
object HostErrnoTable {
    val current: JdkErrnoTable by lazy { buildHostErrnoTable() }
}

/**
 * Linux: `strerror_r` for each errno of [JdkErrnoTable.LINUX_ERRNOS], through `tcp-natives` (FFM on JDK 21 and newer, JNI before),
 * decoded the way the JDK decodes the same call (`sun.jnu.encoding`, `JNU_NewStringPlatform`). Windows: [WindowsFormatMessage]. Darwin's libc is
 * not localized, so it is [JdkErrnoTable.NotLocalized].
 */
private fun buildHostErrnoTable(): JdkErrnoTable {
    val os = System.getProperty("os.name").orEmpty()
    if (os.startsWith("Windows")) return WindowsFormatMessage.table()
    if (os != "Linux") return JdkErrnoTable.NotLocalized
    return try {
        val nat = TcpNatLibrary.open()
        val charset = System.getProperty("sun.jnu.encoding")?.let { Charset.forName(it) } ?: Charset.defaultCharset()
        val buffer = ByteBuffer.allocateDirect(TEXT_BYTES)
        val errnos = JdkErrnoTable.LINUX_ERRNOS
        val texts = Array(errnos.size) { "" }
        for (i in errnos.indices) {
            buffer.clear()
            val length = nat.strerror(errnos[i], buffer)
            if (length <= 0) return JdkErrnoTable.Unavailable("strerror_r(${errnos[i]}) answered $length")
            buffer.limit(length)
            texts[i] = charset.decode(buffer).toString()
        }
        JdkErrnoTable.Built(texts, errnos)
    } catch (refused: TcpNatLoadRefusal) {
        JdkErrnoTable.Unavailable(refused.message)
    } catch (refused: LinkageError) {
        JdkErrnoTable.Unavailable("tcp-natives did not link: ${refused.message}")
    }
}

private const val TEXT_BYTES = 512
