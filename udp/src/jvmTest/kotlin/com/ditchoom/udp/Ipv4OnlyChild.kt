package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import kotlinx.coroutines.runBlocking

/** A process started with `java.net.preferIPv4Stack` ([NativeAccessTests] starts it): prints what IPv6 is answered with there. */
internal object Ipv4OnlyChild {
    @JvmStatic
    fun main(args: Array<String>) {
        runBlocking {
            tell { UdpSocket.bindMulticast(LocalPort.Ephemeral, IpFamily.V6) }
            tell { UdpSocket.connect(Dial("::1", 9)) }
            val channel = UdpSocket.bind(BindTo.loopback(LocalPort.Ephemeral))
            val one = BufferFactory.Default.allocate(1.bytes)
            one.writeByte(1)
            one.resetForRead()
            tell { channel.send(SocketAddress(IpAddress("::1"), Port(9)), one) }
        }
        Runtime.getRuntime().halt(0)
    }

    private inline fun tell(call: () -> Any) =
        println(NativeAccessChild.ANSWER + runCatching { call().toString() }.getOrElse { it::class.simpleName })
}
