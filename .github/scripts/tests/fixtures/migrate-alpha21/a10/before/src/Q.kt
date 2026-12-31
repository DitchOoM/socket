package app

suspend fun q(listener: QuicListener) {
    when (val a = listener.accept()) {
        is QuicAccept.Accepted -> use(a.connection)
        QuicAccept.Closed -> Unit
    }
    val text = "listener.accept()"
}
