package app

suspend fun t(dial: Dial) {
    connectTcp(dial) { }
}
