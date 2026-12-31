package app

suspend fun udp(net: UdpNet, addr: SocketAddress) {
    net.bind(addr, 7)
    net.connect(addr, 8)
}
