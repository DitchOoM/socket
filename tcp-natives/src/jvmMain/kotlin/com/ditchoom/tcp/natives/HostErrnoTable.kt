@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.natives

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.io.OffCaller
import com.ditchoom.io.PreparedErrnoTable
import java.nio.ByteBuffer
import java.nio.charset.Charset

/**
 * This process's [JdkErrnoTable]. Building it loads `tcp-natives` (a temporary file), so it is built by [prepare], where a socket is
 * about to be opened, and never by [current], which a failure's mapping reads: that failure may be a full descriptor table.
 */
@InternalTcpNatApi
object HostErrnoTable {
    private val table = PreparedErrnoTable(build = ::buildHostErrnoTable)

    /** The table as it is now; [JdkErrnoTable.Unavailable] until [prepare] built it. Opens nothing. */
    val current: JdkErrnoTable get() = table.current

    /**
     * Before a socket is opened, off the caller's thread ([on]): builds the table once per process; a build that failed for a
     * passing reason is made again. Whether the table is kept now.
     */
    fun prepare(on: OffCaller): Boolean {
        table.prepare(on)
        return table.kept
    }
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
