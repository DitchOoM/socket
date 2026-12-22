@file:OptIn(InternalIoApi::class, InternalQnetApi::class)

package com.ditchoom.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.JdkErrnoTable
import com.ditchoom.io.PreparedErrnoTable
import com.ditchoom.udp.natives.InternalQnetApi
import com.ditchoom.udp.natives.QnetLoadRefusal
import com.ditchoom.udp.natives.qnetCallsOfThisRuntime
import java.nio.charset.Charset

/**
 * The errnos a send error is told apart by, in Linux's numbers. ENOBUFS (an interface queue with no room) and EAGAIN (a socket
 * with none) both reach the JDK as one exception type and wait differently; EMSGSIZE is the too-large one.
 */
internal object UdpErrnos {
    const val EAGAIN = 11
    const val EMSGSIZE = 90
    const val ENOBUFS = 105

    val LINUX: IntArray = intArrayOf(EAGAIN, EMSGSIZE, ENOBUFS)
}

/**
 * This process's [JdkErrnoTable] for the send errnos, built from `qn_strerror` (qnet's own libc call, so `:udp` does not lean on
 * another transport's natives). Building it may load qnet (a temporary file), so [prepare] builds it where a socket is opened and
 * [current], which a failure's mapping reads, never does: the process may have no descriptor left by then. Linux only: Darwin's and bionic's libc texts are English, and Windows words its
 * errors its own way, so those hosts are [JdkErrnoTable.NotLocalized] and the English words are read there. A Linux JVM whose qnet
 * did not load is [JdkErrnoTable.Unavailable], which names why.
 */
internal object HostErrnoTable {
    private val table = PreparedErrnoTable(build = ::build)

    /** The table as it is now; [JdkErrnoTable.Unavailable] until [prepare] built it. Opens nothing. */
    val current: JdkErrnoTable get() = table.current

    /** Before a socket is opened: builds the table once per process; a build that failed for a passing reason is made again. */
    fun prepare() = table.prepare()

    private fun build(): JdkErrnoTable {
        if (System.getProperty("os.name") != "Linux") return JdkErrnoTable.NotLocalized
        return try {
            tableOf { err, out, capacity -> qnetCallsOfThisRuntime().strerror(err, out, capacity) }
        } catch (refused: QnetLoadRefusal) {
            JdkErrnoTable.Unavailable(refused.message)
        } catch (refused: LinkageError) {
            JdkErrnoTable.Unavailable("qnet did not link: ${refused.message}")
        } catch (closed: UnsupportedOperationException) {
            // A runtime that keeps a direct buffer's address to itself (no --add-opens java.base/java.nio): the English words are left, not a throw out of a send.
            JdkErrnoTable.Unavailable("native memory has no address here: ${closed.message}")
        }
    }

    /** The table [strerror] gives, for every errno of [UdpErrnos.LINUX]; decoded the way the JDK decodes the same call. */
    internal fun tableOf(strerror: (err: Int, out: Long, capacity: Int) -> Int): JdkErrnoTable {
        val charset = System.getProperty("sun.jnu.encoding")?.let { Charset.forName(it) } ?: Charset.defaultCharset()
        val buffer = BufferFactory.deterministic().allocate(TEXT_BYTES.bytes)
        try {
            val address =
                buffer.nativeMemoryAccess?.nativeAddress?.toLong()
                    ?: return JdkErrnoTable.Unavailable("the factory's memory has no native address")
            val errnos = UdpErrnos.LINUX
            val texts = Array(errnos.size) { "" }
            for (i in errnos.indices) {
                val length = strerror(errnos[i], address, TEXT_BYTES)
                if (length <= 0) return JdkErrnoTable.Unavailable("strerror_r(${errnos[i]}) answered $length")
                // Platform boundary: java.lang.String is made from bytes, as the JDK makes the text of the same call.
                @Suppress("NoByteArrayInProd")
                val bytes = ByteArray(length) { buffer.get(it) }
                texts[i] = String(bytes, charset)
            }
            return JdkErrnoTable.Built(texts, errnos)
        } finally {
            buffer.freeNativeMemory()
        }
    }

    private const val TEXT_BYTES = 512
}
