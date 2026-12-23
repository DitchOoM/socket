package com.ditchoom.tcp

import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.lang.reflect.InvocationTargetException
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress

private fun outputOf(vararg command: String): List<String> =
    try {
        val process = ProcessBuilder(*command).redirectErrorStream(true).start()
        process.inputStream
            .bufferedReader()
            .readLines()
            .also { process.waitFor() }
    } catch (e: Exception) {
        println("no answer from ${command.first()}: $e") // a missing tool means the platform cannot say; the caller then skips
        emptyList()
    }

/**
 * On a device: Android has no `ProcessHandle`, lets no app read the system's table of sockets, and its shell tools cannot name a socket.
 * The kernel still says what each of this process's own descriptors is bound to (`getsockname`), so those are asked. The classes are
 * Android's and public there; they are reached by name because this source is the JVM's too.
 */
private object DeviceSockets {
    val here: Boolean = System.getProperty("java.vm.name") == "Dalvik"

    private val parcel = lazy { Class.forName("android.os.ParcelFileDescriptor") }
    private val getsockname = lazy { Class.forName("android.system.Os").getMethod("getsockname", FileDescriptor::class.java) }

    /** What this process's sockets at [port] are bound to. The caller asks while its listener is the only one there. */
    fun boundAt(port: Int): List<InetAddress> =
        File("/proc/self/fd")
            .list()
            .orEmpty()
            .mapNotNull { number ->
                addressOf(number.toInt())
            }.filter { it.port == port }
            .map { it.address }

    /** What the descriptor [number] is bound to, or null where it is closed by now or no internet socket. */
    private fun addressOf(number: Int): InetSocketAddress? {
        val copy =
            try {
                parcel.value.getMethod("fromFd", Int::class.java).invoke(null, number) as Closeable
            } catch (_: InvocationTargetException) {
                return null
            }
        return copy.use {
            try {
                getsockname.value.invoke(null, parcel.value.getMethod("getFileDescriptor").invoke(it)) as? InetSocketAddress
            } catch (_: InvocationTargetException) {
                null
            }
        }
    }

    /** As the other platforms' tools write it: `*` for every address, an IPv6 one in brackets. */
    fun written(address: InetAddress): String =
        when {
            address.isAnyLocalAddress -> "*"
            address is Inet6Address -> "[" + (if (address.isLoopbackAddress) "::1" else address.hostAddress) + "]"
            else -> address.hostAddress.orEmpty()
        }
}

internal actual fun listeningLocalAddresses(port: Int): List<String>? {
    // Never null there: a listener it cannot find is a failure of the caller's check, not a check left out.
    if (DeviceSockets.here) return DeviceSockets.boundAt(port).map(DeviceSockets::written)
    val pid = ProcessHandle.current().pid()
    val lsof = outputOf("lsof", "-nP", "-a", "-p", "$pid", "-iTCP:$port", "-sTCP:LISTEN", "-Fn").filter { it.startsWith("n") }
    if (lsof.isNotEmpty()) return lsof.map { it.removePrefix("n").substringBeforeLast(":") }
    val ss = outputOf("ss", "-Hltn", "sport = :$port")
    return ss
        .map {
            it
                .trim()
                .split(
                    Regex("\\s+"),
                ).getOrElse(3) { "" }
                .substringBeforeLast(":")
        }.filter { it.isNotEmpty() }
        .ifEmpty { null }
}

internal actual fun lanAddress(): String? =
    try {
        DatagramSocket().use { socket ->
            socket.connect(InetAddress.getByName("192.0.2.1"), 9)
            socket.localAddress.hostAddress.takeIf { it != "0.0.0.0" && !it.startsWith("127.") }
        }
    } catch (e: Exception) {
        println("no LAN address: $e")
        null
    }
