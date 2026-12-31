package app

suspend fun e(owner: ConnectionScope) {
    owner.close(Shutdown.Graceful(5.seconds))
}
