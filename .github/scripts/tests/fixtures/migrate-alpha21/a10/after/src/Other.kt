package app

suspend fun other(queue: Channel<Int>, rtc: Peer) {
    rtc.accept()
    queue.accept()
}
