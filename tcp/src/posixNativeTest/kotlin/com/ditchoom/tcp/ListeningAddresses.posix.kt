@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.ditchoom.tcp

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import platform.posix.AF_INET
import platform.posix.INET_ADDRSTRLEN
import platform.posix.SOCK_DGRAM
import platform.posix.close
import platform.posix.connect
import platform.posix.fgets
import platform.posix.getpid
import platform.posix.getsockname
import platform.posix.htons
import platform.posix.inet_ntop
import platform.posix.inet_pton
import platform.posix.pclose
import platform.posix.popen
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar

private fun outputOf(command: String): List<String> {
    val pipe = popen(command, "r") ?: return emptyList()
    val lines = mutableListOf<String>()
    memScoped {
        val buffer = allocArray<kotlinx.cinterop.ByteVar>(512)
        while (fgets(buffer, 512, pipe) != null) lines += buffer.toKString().trimEnd()
    }
    pclose(pipe)
    return lines
}

/** lsof where there is one (macOS), else ss; this process only where the tool can say, else any process's listener on the port. */
internal actual fun listeningLocalAddresses(port: Int): List<String>? {
    val lsof = outputOf("lsof -nP -a -p ${getpid()} -iTCP:$port -sTCP:LISTEN -Fn 2>/dev/null").filter { it.startsWith("n") }
    if (lsof.isNotEmpty()) return lsof.map { it.removePrefix("n").substringBeforeLast(":") }
    val ss = outputOf("ss -Hltn 'sport = :$port' 2>/dev/null")
    return ss.map { it.trim().split(Regex("\\s+")).getOrElse(3) { "" }.substringBeforeLast(":") }.filter { it.isNotEmpty() }.ifEmpty { null }
}

/** The address a datagram socket would use to reach a documentation address: no packet is sent by a UDP connect. */
internal actual fun lanAddress(): String? =
    memScoped {
        val fd = socket(AF_INET, SOCK_DGRAM, 0)
        if (fd < 0) return@memScoped null
        try {
            val target = alloc<sockaddr_in>()
            target.sin_family = AF_INET.convert()
            target.sin_port = htons(9u)
            inet_pton(AF_INET, "192.0.2.1", target.sin_addr.ptr)
            if (connect(fd, target.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()) != 0) return@memScoped null
            val local = alloc<sockaddr_in>()
            val length = alloc<socklen_tVar>()
            length.value = sizeOf<sockaddr_in>().convert()
            if (getsockname(fd, local.ptr.reinterpret<sockaddr>(), length.ptr) != 0) return@memScoped null
            val text = allocArray<kotlinx.cinterop.ByteVar>(INET_ADDRSTRLEN)
            inet_ntop(AF_INET, local.sin_addr.ptr, text, INET_ADDRSTRLEN.convert())
            text.toKString().takeIf { it != "0.0.0.0" && !it.startsWith("127.") }
        } finally {
            close(fd)
        }
    }
